package local.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class QdrantIndexTest {
    private record Request(String method, String path, JsonNode body, String key) {}
    private final ObjectMapper json = new ObjectMapper();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final Map<String, JsonNode> points = new ConcurrentHashMap<>();
    private volatile boolean online = true, invalidResult;
    private volatile String collection;
    private HttpServer server;
    @TempDir Path dir;

    @BeforeEach
    void serve() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/collections", this::handle);
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    private QdrantIndex index() {
        return new QdrantIndex(json, server.getAddress().getPort(), "test-key", "test-library");
    }

    // Only the REST subset used by the adapter, with deliberate non-local scores.
    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String method = exchange.getRequestMethod(), path = exchange.getRequestURI().getPath();
            JsonNode body = json.readTree(exchange.getRequestBody().readAllBytes());
            requests.add(new Request(method, path, body, exchange.getRequestHeaders().getFirst("api-key")));
            if (!online) {
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            Object result;
            if (path.equals("/collections")) {
                result = Map.of("collections", collection == null ? List.of() : List.of(Map.of("name", collection)));
            } else if (path.endsWith("/points")) {
                for (var point : body.path("points")) points.put(point.path("id").asText(), point);
                result = Map.of("status", "completed");
            } else if (method.equals("PUT")) {
                collection = path.substring("/collections/".length());
                result = true;
            } else {
                var matches = points.values().stream().filter(p -> matches(p.path("payload"), body.path("filter"))).toList();
                if (path.endsWith("/count")) result = Map.of("count", matches.size());
                else if (path.endsWith("/delete")) {
                    matches.forEach(p -> points.remove(p.path("id").asText()));
                    result = Map.of("status", "completed");
                } else if (path.endsWith("/query")) {
                    var hits = matches.stream().limit(body.path("limit").asInt()).map(p -> Map.of(
                            "id", invalidResult ? "unexpected" : p.path("id").asText(), "payload", p.path("payload"),
                            "score", p.at("/payload/offset").asInt() == 0 ? .23 : .98)).toList();
                    result = Map.of("points", hits);
                } else {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
            }
            byte[] response = json.writeValueAsBytes(Map.of("status", "ok", "result", result));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private static boolean matches(JsonNode payload, JsonNode filter) {
        for (String type : List.of("must", "must_not")) {
            for (var rule : filter.path(type)) {
                JsonNode field = payload.path(rule.path("key").asText());
                boolean ok = field.equals(rule.at("/match/value"));
                for (var value : rule.at("/match/any")) ok |= value.equals(field);
                if (ok != type.equals("must")) return false;
            }
        }
        return true;
    }

    private KnowledgeBase library() throws IOException {
        return new KnowledgeBase(new FileSegments(dir), new ParentCache.Local(), new VectorIndexTest.FakeModel(),
                .40, index(), null);
    }

    @Test
    void usesDatabaseScoresAndFiltersBeforeRankingWithoutSendingText() throws Exception {
        try (var kb = library()) {
            var doc = kb.add("private.md", "# 宾馆\n住宿价格\n# 高铁\n列车票价".getBytes(UTF_8));
            kb.add("other.md", "另一份宾馆文档".getBytes(UTF_8));
            kb.retrieve("旅舍", 1, null, "vector");
            var result = kb.retrieve("旅舍", 1, doc.id(), "vector");
            assertEquals("qdrant", result.trace().recall().vectorBackend());
            assertEquals(.98, result.trace().matches().getFirst().cosine(), 1e-9);
            assertTrue(result.hits().getFirst().text().contains("高铁"));
            assertEquals(3, kb.vectorStatus().database().synced());
            var queries = requests.stream().filter(r -> r.path.endsWith("/query")).toList();
            assertEquals(2, queries.size());
            var last = queries.getLast().body;
            assertEquals(1, last.at("/filter/must/1/match/any").size());
            assertEquals("owner", last.at("/filter/must/0/key").asText());
            assertEquals("version", last.at("/filter/must/1/key").asText());
            assertEquals(2, last.path("limit").asInt());
            assertFalse(last.path("with_vector").asBoolean(true));
            assertEquals("Cosine", requests.stream().filter(r -> r.body.has("vectors"))
                    .findFirst().orElseThrow().body.at("/vectors/distance").asText());
            assertTrue(requests.stream().allMatch(r -> "test-key".equals(r.key)));
            for (Request req : requests) {
                String serialized = req.body.toString();
                assertFalse(serialized.contains("旅舍") || serialized.contains("高铁") ||
                        serialized.contains("宾馆") || serialized.contains("private.md") || serialized.contains("test-key"));
            }
            for (var p : points.values()) {
                var payload = p.path("payload");
                assertEquals(4, payload.size());
                for (String key : List.of("owner", "document", "version", "offset")) assertTrue(payload.has(key));
            }
        }
    }

    @Test
    void incompleteInvalidOrOfflineDatabaseFallsBackToExactVectorsAndRecovers() throws Exception {
        try (var kb = library()) {
            kb.add("test.md", "# 宾馆\n住宿价格\n# 高铁\n列车票价".getBytes(UTF_8));
            assertEquals("qdrant", kb.retrieve("旅舍", 3, null, "vector").trace().recall().vectorBackend());
            points.clear();
            for (int i = 0; i < 3; i++) {
                invalidResult = i == 1;
                online = i != 2;
                var result = kb.retrieve("旅舍", 3, null, "vector");
                var recall = result.trace().recall();
                assertEquals("local", recall.vectorBackend());
                assertEquals("vector", recall.used());
                assertNotNull(recall.databaseWarning());
                assertNull(recall.warning());
                assertTrue(result.hits().getFirst().text().contains("宾馆"));
                assertEquals("degraded", kb.vectorStatus().database().state());
                online = true;
                invalidResult = false;
                var recovered = kb.retrieve("旅舍", 3, null, "hybrid").trace().recall();
                assertEquals("qdrant", recovered.vectorBackend());
                assertNull(recovered.databaseWarning());
                assertEquals(2, points.size());
            }
        }
    }

    @Test
    void replacementEvictsOldPointsEvenWhenReembeddingIsUnavailable() throws Exception {
        var model = new VectorIndexTest.FakeModel();
        try (var kb = new KnowledgeBase(new FileSegments(dir), new ParentCache.Local(), model, .4, index(), null)) {
            var doc = kb.add("test.md", "宾馆旧标准".getBytes(UTF_8));
            assertEquals("qdrant", kb.retrieve("宾馆", 1, null, "hybrid").trace().recall().vectorBackend());
            assertEquals(1, points.size());
            model.offline = true;
            kb.add(doc.name(), "宾馆新标准".getBytes(UTF_8), doc.version());
            var result = kb.retrieve("宾馆", 1, null, "hybrid");
            assertEquals("bm25", result.trace().recall().used());
            assertTrue(result.hits().getFirst().text().contains("新标准"));
        }
        assertTrue(points.isEmpty());
    }

    @Test
    void batchesAndReconcilesOnReplacementDeletionAndRestart() throws Exception {
        String name = "test.md";
        try (var kb = library()) {
            var sections = new StringBuilder();
            for (int i = 0; i < 50; i++) sections.append("# 宾馆").append(i).append("\n正文\n");
            var doc = kb.add(name, sections.toString().getBytes(UTF_8));
            assertEquals("qdrant", kb.retrieve("旅舍", 2, null, "vector").trace().recall().vectorBackend());
            assertEquals(50, points.size());
            assertEquals(List.of(48, 2), requests.stream().filter(r -> r.body.has("points"))
                    .map(r -> r.body.path("points").size()).toList());
            assertEquals(24, requests.stream().filter(r -> r.path.endsWith("/query"))
                    .findFirst().orElseThrow().body.path("limit").asInt());
            var old = Set.copyOf(points.keySet());
            kb.add(name, "宾馆新标准".getBytes(UTF_8), doc.version());
            assertEquals("qdrant", kb.retrieve("旅舍", 1, null, "vector").trace().recall().vectorBackend());
            assertEquals(1, points.size());
            assertTrue(Collections.disjoint(old, points.keySet()));
        }
        requests.clear();
        try (var kb = library()) {
            assertEquals("qdrant", kb.retrieve("旅舍", 1, null, "vector").trace().recall().vectorBackend());
            assertTrue(requests.stream().noneMatch(r -> r.body.has("points")));
            assertTrue(kb.delete(kb.list().getFirst().id()));
        }
        assertTrue(points.isEmpty());
    }
}
