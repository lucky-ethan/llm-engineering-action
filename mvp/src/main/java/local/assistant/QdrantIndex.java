package local.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Qdrant REST client. Only vectors, opaque revision identifiers and child offsets leave the JVM. */
final class QdrantIndex implements VectorDatabase {
    private static final Logger log = LoggerFactory.getLogger(QdrantIndex.class);
    private static final String DEGRADED = "Qdrant 暂不可用，已保留本地向量索引。";
    private static final int BATCH = 48;
    private final ObjectMapper json;
    private final String endpoint, token, owner, prefix;
    private final ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("qdrant-sync").factory());
    // A null value reserves a document while its vectors are still being built.
    private final Map<String, VectorData> active = new HashMap<>();
    private CompletableFuture<Void> pending = CompletableFuture.completedFuture(null);
    private ScheduledFuture<?> retry;
    private boolean syncing, closed;
    private long revision;
    private int synced;
    private String error = "";

    QdrantIndex(ObjectMapper json, int port, String token, String namespace) {
        if (port < 1 || port > 65535 || namespace.isBlank()) throw new IllegalArgumentException("无效的 Qdrant 配置");
        this.json = json;
        this.endpoint = "http://127.0.0.1:" + port + "/collections";
        this.token = token;
        this.owner = KnowledgeBase.digest(("travel-desk-v1\n" + namespace).getBytes(UTF_8));
        this.prefix = "traveldesk_" + owner.substring(0, 24) + "_";
    }

    public void start() { schedule(); }

    public synchronized void reserve(String id) {
        active.put(id, null);
        revision++;
    }

    public synchronized void publish(String id, VectorData vectors) {
        active.put(id, vectors);
        revision++;
        schedule();
    }

    public synchronized void remove(String id) {
        active.remove(id);
        revision++;
        schedule();
    }

    public synchronized Status status() {
        String state = !error.isEmpty() ? "degraded" : syncing || active.containsValue(null) ? "syncing" : "ready";
        return new Status("qdrant", state, synced, error);
    }

    private synchronized CompletableFuture<Void> schedule() {
        if (!syncing && !closed) {
            if (retry != null) retry.cancel(false);
            syncing = true;
            pending = CompletableFuture.runAsync(this::update, writer);
        }
        return pending;
    }

    private synchronized void failed() {
        error = DEGRADED;
        synced = 0;
        if (!closed && !syncing && (retry == null || retry.isDone())) {
            retry = writer.schedule(this::schedule, 15, TimeUnit.SECONDS);
        }
    }

    private void update() {
        while (true) {
            long version;
            Map<String, VectorData> snapshot;
            synchronized (this) {
                version = revision;
                snapshot = new HashMap<>(active);
            }
            String failure = "";
            try {
                reconcile(snapshot);
            } catch (IOException | RuntimeException e) {
                failure = DEGRADED;
                log.warn("Qdrant sync failed ({}). Keeping local vectors.", e.getClass().getSimpleName());
            }
            synchronized (this) {
                error = failure;
                if (version != revision && !Thread.currentThread().isInterrupted()) continue;
                synced = error.isEmpty() ? snapshot.values().stream().filter(Objects::nonNull)
                        .mapToInt(v -> v.rows().length).sum() : 0;
                syncing = false;
                if (!failure.isEmpty()) failed();
                return;
            }
        }
    }

    private void reconcile(Map<String, VectorData> snapshot) throws IOException {
        Set<String> existing = new HashSet<>();
        JsonNode collections = call("GET", "", null).path("collections");
        if (!collections.isArray()) throw new IOException("Missing collection list");
        for (JsonNode c : collections) {
            String name = c.path("name").asText();
            if (name.matches(prefix + "[0-9]{1,4}")) existing.add(name);
        }
        Map<String, List<String>> keep = new HashMap<>();
        List<String> building = new ArrayList<>();
        for (var entry : snapshot.entrySet()) {
            var data = entry.getValue();
            if (data == null) {
                building.add(entry.getKey());
                continue;
            }
            String collection = prefix + data.dimensions();
            if (existing.add(collection)) {
                call("PUT", "/" + collection, Map.of("vectors", Map.of("size", data.dimensions(), "distance", "Cosine")));
            }
            keep.computeIfAbsent(collection, ignored -> new ArrayList<>()).add(data.key());
            var filter = filter(List.of(data.key()));
            if (count(collection, filter) != data.rows().length) {
                upsert(collection, entry.getKey(), data);
                if (count(collection, filter) != data.rows().length) throw new IOException("Incomplete index");
            }
        }
        // Purge obsolete revisions only in this library. Keep reservations for unfinished uploads.
        for (String name : existing) {
            List<Object> retained = new ArrayList<>();
            if (keep.containsKey(name)) retained.add(any("version", keep.get(name)));
            if (!building.isEmpty()) retained.add(any("document", building));
            Map<String, Object> stale = new HashMap<>();
            stale.put("must", List.of(owned()));
            if (!retained.isEmpty()) stale.put("must_not", retained);
            if (count(name, stale) > 0) {
                call("POST", "/" + name + "/points/delete?wait=true", Map.of("filter", stale));
            }
        }
    }

    private void upsert(String collection, String id, VectorData data) throws IOException {
        for (int start = 0; start < data.rows().length; start += BATCH) {
            List<Object> points = new ArrayList<>();
            for (int i = start; i < Math.min(start + BATCH, data.rows().length); i++) {
                points.add(Map.of("id", pointId(data.key(), i), "vector", data.rows()[i],
                        "payload", Map.of("owner", owner, "document", id, "version", data.key(), "offset", i)));
            }
            call("PUT", "/" + collection + "/points?wait=true", Map.of("points", points));
        }
    }

    private static String pointId(String key, int offset) {
        return UUID.nameUUIDFromBytes((key + ":" + offset).getBytes(UTF_8)).toString();
    }
    private Map<String, Object> owned() { return Map.of("key", "owner", "match", Map.of("value", owner)); }
    private static Map<String, Object> any(String key, Collection<String> values) {
        return Map.of("key", key, "match", Map.of("any", values));
    }
    private Map<String, Object> filter(Collection<String> keys) {
        return Map.of("must", List.of(owned(), any("version", keys)));
    }

    private int count(String collection, Map<String, Object> filter) throws IOException {
        JsonNode count = call("POST", "/" + collection + "/points/count", Map.of("exact", true, "filter", filter))
                .path("count");
        if (!count.isIntegralNumber() || !count.canConvertToInt() || count.intValue() < 0) {
            throw new IOException("Invalid Qdrant count");
        }
        return count.intValue();
    }

    public double[] search(List<VectorData> documents, float[] query, int limit) throws IOException, InterruptedException {
        CompletableFuture<Void> sync;
        synchronized (this) {
            sync = error.isEmpty() ? pending : schedule();
        }
        try {
            sync.get(2, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("Qdrant index not ready", e);
        }
        synchronized (this) {
            if (!error.isEmpty() || closed) throw new IOException("Qdrant unavailable");
        }
        try {
            return query(documents, query, limit);
        } catch (IOException | RuntimeException e) {
            failed();
            throw new IOException("Qdrant query failed", e);
        }
    }

    private record Range(int start, int length) {}
    private double[] query(List<VectorData> documents, float[] query, int limit) throws IOException {
        String name = prefix + query.length;
        Map<String, Range> offsets = new HashMap<>();
        int size = 0;
        for (VectorData data : documents) {
            offsets.put(data.key(), new Range(size, data.rows().length));
            size += data.rows().length;
        }
        var filter = filter(offsets.keySet());
        // A restored empty volume or a partial write must not masquerade as "no matches".
        if (count(name, filter) != size) throw new IOException("Version mismatch");
        int take = Math.min(size, limit);
        var result = call("POST", "/" + name + "/points/query", Map.of(
                "query", query, "filter", filter, "limit", take, "with_vector", false,
                "with_payload", List.of("version", "offset"))).path("points");
        if (!result.isArray() || result.size() != take) throw new IOException("Incomplete vector response");
        double[] values = new double[size];
        var seen = new HashSet<Integer>();
        for (JsonNode point : result) {
            String version = point.at("/payload/version").asText();
            Range range = offsets.get(version);
            JsonNode position = point.at("/payload/offset");
            int offset = position.intValue();
            double score = point.path("score").doubleValue();
            if (range == null || !position.isIntegralNumber() || !position.canConvertToInt() ||
                    !point.path("score").isNumber() || offset < 0 || offset >= range.length || !seen.add(range.start + offset)
                    || !pointId(version, offset).equals(point.path("id").asText()) || !Double.isFinite(score)) {
                throw new IOException("Invalid point");
            }
            values[range.start + offset] = Math.clamp(score, -1.0, 1.0);
        }
        return values;
    }

    private JsonNode call(String method, String path, Object body) throws IOException {
        var url = URI.create(endpoint + path).toURL();
        var c = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        c.setRequestMethod(method);
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(600);
        c.setReadTimeout(4000);
        if (!token.isBlank()) c.setRequestProperty("api-key", token);
        try {
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (var out = c.getOutputStream()) { json.writeValue(out, body); }
            }
            if (c.getResponseCode() != 200) throw new IOException("Qdrant HTTP " + c.getResponseCode());
            try (var in = c.getInputStream()) {
                var response = json.readTree(in);
                if (response == null || !"ok".equals(response.path("status").asText()) || !response.hasNonNull("result")) {
                    throw new IOException("Qdrant response incomplete");
                }
                return response.get("result");
            }
        } finally {
            c.disconnect();
        }
    }

    public void close() {
        synchronized (this) {
            closed = true;
            if (retry != null) retry.cancel(false);
        }
        writer.shutdown();
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) writer.shutdownNow();
        } catch (InterruptedException e) {
            writer.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
