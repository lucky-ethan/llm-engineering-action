package local.assistant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.locks.Lock;

/** Versioned child embeddings, shared by Qdrant and the local exact cosine fallback. */
final class VectorIndex implements AutoCloseable {
    static final int MAX_DIMENSIONS = 4096;
    private static final int BATCH = 12;
    private static final Logger log = LoggerFactory.getLogger(VectorIndex.class);
    private static final String BUILDING = "向量索引正在建立，请稍后重试。";
    private static final String UNAVAILABLE = "无法连接本机向量服务，请检查 Ollama。";

    record Status(String model, int total, int indexed, int building, int processed, int dimensions, String message,
                  VectorDatabase.Status database, Reranker.Status reranker) {}
    record Scores(double[] values, int dimensions, String error, String backend, String databaseWarning) {
        Scores(double[] values, int dimensions, String error) {
            this(values, dimensions, error, error == null ? "local" : "none", null);
        }
        static Scores failed(String reason) { return new Scores(null, 0, reason); }
    }

    private final EmbeddingModel model;
    private final SegmentStore store;
    private final VectorDatabase remote;
    private final Lock revisionGate;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("child-vector-index").factory());
    private volatile boolean closed;

    VectorIndex(EmbeddingModel model, SegmentStore store, Lock revisionGate, VectorDatabase remote) {
        this.model = model;
        this.store = store;
        this.revisionGate = revisionGate;
        this.remote = remote;
    }

    String modelName() { return model == null ? "" : model.name(); }
    boolean enabled() { return model != null; }

    // Pages are owned by the same immutable entry as its BM25 statistics. Never update a page in place
    // for a new revision, even if the filename, number of chunks and vector dimension all match.
    final class Page {
        final KnowledgeBase.Doc doc;
        private final List<String> texts;
        private volatile VectorData data;
        private volatile boolean retired;
        private volatile String error = "";
        private volatile int processed;
        private volatile CompletableFuture<Void> job;

        Page(KnowledgeBase.Doc doc, List<String> texts) {
            this.doc = doc;
            this.texts = List.copyOf(texts);
        }

        void reserve() {
            if (remote != null) remote.reserve(doc.id());
        }

        void retire() {
            retired = true;
            if (remote != null) remote.remove(doc.id());
        }

        synchronized CompletableFuture<Void> ensure(String digest) {
            if (!enabled() || retired || closed) return CompletableFuture.completedFuture(null);
            if (job != null && !job.isDone()) return job;
            if (data != null && digest != null && data.key().equals(key(digest))) {
                error = "";
                return CompletableFuture.completedFuture(null);
            }
            error = "";
            processed = 0;
            job = CompletableFuture.runAsync(() -> build(digest), worker);
            return job;
        }

        private String key(String digest) { return VectorData.key(doc, model.name(), digest); }

        private void build(String requestedDigest) {
            if (retired || closed) return;
            try {
                String digest = requestedDigest != null ? requestedDigest : model.digest();
                String key = key(digest);
                VectorData restored = null;
                try {
                    restored = VectorData.decode(store.loadVectors(doc), key, doc.chunks());
                } catch (IOException e) {
                    log.warn("Could not load the derived vector index, rebuilding it.");
                }
                if (restored != null) {
                    publish(restored, null);
                    return;
                }
                float[][] vectors = new float[texts.size()][];
                for (int from = 0; from < texts.size(); from += BATCH) {
                    if (retired || closed) return;
                    var batch = texts.subList(from, Math.min(from + BATCH, texts.size()));
                    float[][] part = normalized(batch, null);
                    if (from > 0 && part[0].length != vectors[0].length) throw invalid();
                    System.arraycopy(part, 0, vectors, from, part.length);
                    processed = from + part.length;
                }
                if (retired || closed) return;
                if (!digest.equals(model.digest())) {
                    throw new EmbeddingModel.Unavailable("向量模型版本已变化，请重新检索。");
                }
                var ready = new VectorData(key, vectors);
                publish(ready, ready.encode());
            } catch (IOException | RuntimeException e) {
                error = reason(e);
            }
        }

        // Retire and publish share the revision gate. Network writes run on the database's own worker.
        private void publish(VectorData ready, byte[] bytes) {
            revisionGate.lock();
            try {
                if (retired || closed) return;
                data = ready;
                processed = doc.chunks();
                if (remote != null) remote.publish(doc.id(), ready);
                if (bytes != null) {
                    try {
                        store.saveVectors(doc, bytes);
                    } catch (IOException e) {
                        log.warn("Vector persistence failed. The in-memory index remains usable.");
                    }
                }
            } finally {
                revisionGate.unlock();
            }
        }
    }

    Status status(List<Page> pages, Reranker.Status reranker) {
        int total = 0, indexed = 0, building = 0, processed = 0, dim = 0;
        String message = enabled() ? "" : "未启用向量模型。";
        for (Page page : pages) {
            int count = page.doc.chunks();
            total += count;
            var job = page.job;
            if (job != null && !job.isDone()) {
                building += count;
                processed += page.processed;
            }
            else if (!page.error.isEmpty()) message = page.error;
            else if (page.data != null) {
                indexed += count;
                dim = page.data.dimensions();
            }
        }
        var database = remote == null ? new VectorDatabase.Status("local", "ready", indexed, "") : remote.status();
        // Only expose counts for pages within this request's document scope.
        if (remote!=null) {
            int synced="ready".equals(database.state()) ? indexed : 0;
            database=new VectorDatabase.Status(database.backend(),database.state(),synced,database.message());
        }
        return new Status(modelName(), total, indexed, building, processed + indexed, dim, message, database, reranker);
    }

    // Only use a complete, same-model snapshot. Do not silently bias retrieval toward finished files.
    Scores score(String query, List<Page> pages, int window, List<TokenUsage.Call> usage) {
        if (!enabled()) return Scores.failed("未启用向量模型。");
        try {
            String digest = model.digest();
            var jobs = pages.stream().map(page -> page.ensure(digest)).toArray(CompletableFuture<?>[]::new);
            CompletableFuture.allOf(jobs).get(6, TimeUnit.SECONDS);
            var data = new ArrayList<VectorData>();
            int total = 0;
            for (Page page : pages) {
                VectorData vectors = page.data;
                if (vectors == null || !vectors.key().equals(page.key(digest))) {
                    return Scores.failed(page.error.isBlank() ? BUILDING : page.error);
                }
                total += vectors.rows().length;
                data.add(vectors);
            }
            float[] q = normalized(List.of(model.query(query)), usage)[0];
            if (!digest.equals(model.digest())) return Scores.failed("向量模型版本已变化，请重新检索。");
            for (VectorData matrix : data) if (matrix.dimensions() != q.length) throw invalid();
            String warning = null;
            if (remote != null) {
                try {
                    return new Scores(remote.search(data, q, window), q.length, null, "qdrant", null);
                } catch (IOException | RuntimeException e) {
                    warning = "Qdrant 暂不可用或索引未就绪，已使用本地向量检索。";
                }
            }
            double[] similarities = new double[total];
            int i = 0;
            for (VectorData matrix : data) {
                for (float[] row : matrix.rows()) {
                    double score = 0;
                    for (int j = 0; j < q.length; j++) score += (double) row[j] * q[j];
                    similarities[i++] = Math.clamp(score, -1.0, 1.0);
                }
            }
            return new Scores(similarities, q.length, null, "local", warning);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Scores.failed("向量检索已中断。");
        } catch (TimeoutException e) {
            return Scores.failed(BUILDING);
        } catch (IOException | ExecutionException | RuntimeException e) {
            return Scores.failed(reason(e));
        }
    }

    private float[][] normalized(List<String> texts, List<TokenUsage.Call> usage) throws IOException {
        float[][] batch = usage == null ? model.embed(texts) : model.embedQuery(texts, usage::add);
        if (batch == null || batch.length != texts.size()) throw invalid();
        for (float[] row : batch) {
            if (row == null || row.length == 0 || row.length > MAX_DIMENSIONS || row.length != batch[0].length) {
                throw invalid();
            }
            double sum = 0;
            for (float v : row) sum += (double) v * v;
            if (!Double.isFinite(sum) || sum == 0) throw invalid();
            double norm = Math.sqrt(sum);
            for (int i = 0; i < row.length; i++) row[i] = (float) (row[i] / norm);
        }
        return batch;
    }

    private static EmbeddingModel.Unavailable invalid() {
        return new EmbeddingModel.Unavailable("向量数量、数值或维度无效，请检查本机向量模型。");
    }

    private static String reason(Exception error) {
        return error instanceof EmbeddingModel.Unavailable ? error.getMessage() : UNAVAILABLE;
    }

    public void close() {
        closed = true;
        worker.shutdownNow();
        if (remote != null) remote.close();
    }
}
