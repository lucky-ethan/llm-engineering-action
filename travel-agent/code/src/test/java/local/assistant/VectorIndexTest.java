package local.assistant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class VectorIndexTest {
    @TempDir Path dir;
    private static final String HOTEL = "宾馆限额为每晚五百元。";
    private static final String ASK = "旅舍价格";

    static class FakeModel implements EmbeddingModel {
        volatile String id = "weights-1";
        volatile boolean offline;
        final List<List<String>> batches = new CopyOnWriteArrayList<>();
        final AtomicInteger queries = new AtomicInteger();
        volatile Function<String, float[]> mapping = this::vector;

        public String name() { return "local-test"; }
        public String digest() throws IOException {
            if (offline) throw new IOException("offline");
            return id;
        }
        public String query(String text) { return "Q:" + text; }
        public float[][] embed(List<String> texts) throws IOException {
            if (offline) throw new IOException("offline");
            if (texts.getFirst().startsWith("Q:")) queries.incrementAndGet();
            else batches.add(List.copyOf(texts));
            return texts.stream().map(mapping).toArray(float[][]::new);
        }
        float[] vector(String text) {
            if (text.contains("旅舍") || text.contains("宾馆")) return new float[]{8, 0, 0};
            if (text.contains("高铁") || text.contains("列车")) return new float[]{0, 3, 0};
            return new float[]{0, 0, 2};
        }
    }

    private KnowledgeBase open(EmbeddingModel model) throws IOException {
        return new KnowledgeBase(new FileSegments(dir), new ParentCache.Local(), model, .4);
    }

    private Path indexFile(KnowledgeBase.Doc doc) {
        return dir.resolve(".vectors-" + doc.id() + ".bin");
    }

    @Test
    void synonymMatchesWithoutKeywordOverlapAndUsesTheExistingParentCache() throws IOException {
        var model = new FakeModel();
        try (var kb = open(model)) {
            var hotel = kb.add("住宿.md", ("# 宾馆\n" + "甲".repeat(705) + "每晚五百元").getBytes(UTF_8));
            var train = kb.add("出行.md", "高铁二等座".getBytes(UTF_8));
            assertTrue(kb.retrieve(ASK, 3, null, "bm25").hits().isEmpty());
            assertEquals(0, model.queries.get());
            var cold = kb.retrieve(ASK, 3, null, "vector");
            assertEquals(1, cold.hits().size());
            assertEquals(hotel.id(), cold.hits().getFirst().id());
            assertTrue(cold.hits().getFirst().text().endsWith("五百元"));
            assertEquals(2, cold.trace().recall().vectorCount());
            assertEquals(0, cold.trace().recall().bm25Count());
            assertEquals(1, cold.trace().l3Reads());
            assertEquals(1, cold.trace().l1Hits());
            assertEquals(1.0, cold.trace().matches().getFirst().cosine(), 1e-6);
            assertNull(cold.trace().matches().getFirst().rrfScore());
            assertTrue(kb.retrieve(ASK, 3, train.id(), "hybrid").hits().isEmpty());
            var hybrid = kb.retrieve(ASK, 3, hotel.id(), null);
            assertEquals("hybrid", hybrid.trace().recall().used());
            assertEquals(1, hybrid.trace().l2Hits());
            assertEquals(1.0 / 61, hybrid.trace().matches().getFirst().rrfScore(), 1e-12);
            assertEquals(3, kb.vectorStatus().indexed());
            assertEquals(3, model.batches.stream().mapToInt(List::size).sum());
            assertTrue(model.batches.getFirst().stream().allMatch(s -> s.startsWith("# 宾馆\n") && s.length() < 500));
        }
    }

    @Test
    void neverExposesAStaleMatrixAcrossReplacementDeleteOrReinstall() throws Exception {
        var model = new FakeModel();
        try (var kb = open(model)) {
            var doc = kb.add("说明.md", HOTEL.getBytes(UTF_8));
            assertEquals(1, kb.retrieve(ASK, 2, doc.id(), "vector").hits().size());
            model.id = "weights-2";
            assertEquals(1, kb.retrieve(ASK, 2, doc.id(), "vector").hits().size());
            assertEquals(2, model.batches.size());
            var replacement = kb.add(doc.name(), "高铁二等座".getBytes(UTF_8));
            assertTrue(kb.retrieve(ASK, 2, doc.id(), "vector").hits().isEmpty());
            var match = kb.retrieve("列车", 1, null, "vector").trace().matches().getFirst();
            assertEquals(replacement.version(), match.version());
            assertTrue(Files.exists(indexFile(doc)));
            assertTrue(kb.delete(doc.id()));
            assertFalse(Files.exists(indexFile(doc)));
            assertEquals(0, kb.vectorStatus().total());
            assertTrue(kb.retrieve("列车", 2, null, "vector").hits().isEmpty());
        }
    }

    @Test
    void persistsByVersionAndRebuildsAfterCorruptionOrExternalEdit() throws Exception {
        var model = new FakeModel();
        KnowledgeBase.Doc doc;
        try (var kb = open(model)) {
            doc = kb.add("文档.md", HOTEL.getBytes(UTF_8));
            assertEquals(1, kb.retrieve(ASK, 1, null, "vector").hits().size());
        }
        try (var kb = open(model)) {
            assertEquals(HOTEL, kb.retrieve(ASK, 1, null, "vector").hits().getFirst().text());
            assertEquals(1, model.batches.size());
        }
        byte[] bytes = Files.readAllBytes(indexFile(doc));
        bytes[bytes.length - 1] ^= 1;
        Files.write(indexFile(doc), bytes);
        try (var kb = open(model)) {
            assertEquals(HOTEL, kb.retrieve(ASK, 1, null, "vector").hits().getFirst().text());
            assertEquals(2, model.batches.size());
        }
        Files.writeString(dir.resolve(doc.name()), "高铁");
        try (var kb = open(model)) {
            assertTrue(kb.retrieve(ASK, 1, null, "vector").hits().isEmpty());
            assertEquals(3, model.batches.size());
        }
    }

    @Test
    void offlineHybridUsesWordsAndVectorOnlyFailsVisiblyThenRecovers() throws Exception {
        var model = new FakeModel();
        model.offline = true;
        try (var kb = open(model)) {
            kb.add("文档.md", HOTEL.getBytes(UTF_8));
            var hybrid = kb.retrieve("宾馆", 3, null, "hybrid");
            assertEquals("bm25", hybrid.trace().recall().used());
            assertNotNull(hybrid.trace().recall().warning());
            assertEquals(1, hybrid.hits().size());
            var strict = kb.retrieve("宾馆", 3, null, "vector");
            assertTrue(strict.hits().isEmpty());
            assertEquals("none", strict.trace().recall().used());
            assertEquals(0, strict.trace().l3Reads());
            assertNull(kb.retrieve("宾馆", 3, null, "bm25").trace().recall().warning());
            model.offline = false;
            var recovered = kb.retrieve(ASK, 1, null, "hybrid");
            assertEquals("hybrid", recovered.trace().recall().used());
            assertEquals(HOTEL, recovered.hits().getFirst().text());
        }
    }

    @Test
    void invalidVectorsDoNotPoisonLocalDataOrFabricateSimilarity() throws Exception {
        var model = new FakeModel();
        model.mapping = ignored -> new float[]{Float.NaN, 0};
        try (var kb = open(model)) {
            var doc = kb.add("文档.md", HOTEL.getBytes(UTF_8));
            var bad = kb.retrieve("宾馆", 3, null, "hybrid");
            assertEquals("bm25", bad.trace().recall().used());
            assertEquals(1, bad.hits().size());
            assertFalse(Files.exists(indexFile(doc)));
            model.mapping = model::vector;
            assertEquals(1, kb.retrieve(ASK, 2, null, "vector").hits().size());
            for (float[] invalid : List.of(new float[0], new float[]{1, 0}, new float[]{0, 0, 0},
                    new float[]{1, Float.POSITIVE_INFINITY, 0})) {
                model.mapping = ignored -> invalid;
                assertEquals("none", kb.retrieve(ASK, 3, null, "vector").trace().recall().used());
            }
        }
    }

    @Test
    void largeUploadsBatchChildrenAndConcurrentQueriesShareTheBuild() throws Exception {
        var model = new FakeModel();
        String text = String.join("\n", IntStream.range(0, 29).mapToObj(i -> "# 宾馆" + i + "\n价格表").toList());
        try (var kb = open(model); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            kb.add("文档.md", text.getBytes(UTF_8));
            var results = IntStream.range(0, 10).mapToObj(i -> pool.submit(() ->
                    kb.retrieve(ASK, 3, null, "vector"))).toList();
            for (var result : results) {
                var r = result.get(5, TimeUnit.SECONDS);
                assertEquals(3, r.hits().size());
                assertEquals(24, r.trace().recall().vectorCount());
            }
            assertEquals(List.of(12, 12, 5), model.batches.stream().map(List::size).toList());
            assertEquals(10, model.queries.get());
        }
    }

    @Test
    void deleteDuringBuildCannotResurrectAnIndexOrDelayKeywordSearch() throws Exception {
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var model = new FakeModel() {
            public float[][] embed(List<String> inputs) throws IOException {
                if (inputs.contains(HOTEL)) {
                    started.countDown();
                    try {
                        if (!resume.await(5, TimeUnit.SECONDS)) throw new IOException("timeout");
                    } catch (InterruptedException e) { throw new IOException(e); }
                }
                return super.embed(inputs);
            }
        };
        try (var kb = open(model)) {
            var old = kb.add("old.md", HOTEL.getBytes(UTF_8));
            assertTrue(started.await(3, TimeUnit.SECONDS));
            assertEquals(1, kb.retrieve("宾馆", 3, null, "bm25").hits().size());
            assertEquals(1, kb.vectorStatus().building());
            assertTrue(kb.delete(old.id()));
            var current = kb.add("new.md", "高铁".getBytes(UTF_8));
            resume.countDown();
            assertEquals(current.id(), kb.retrieve("列车", 3, null, "vector").hits().getFirst().id());
            assertFalse(Files.exists(indexFile(old)));
        } finally { resume.countDown(); }
    }

    @Test
    void changesDuringQueryAreRecheckedBeforeParentExpansion() throws Exception {
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var model = new FakeModel() {
            public float[][] embed(List<String> texts) throws IOException {
                if (texts.getFirst().startsWith("Q:")) {
                    started.countDown();
                    try {
                        if (!resume.await(5, TimeUnit.SECONDS)) throw new IOException("timeout");
                    } catch (InterruptedException e) { throw new IOException(e); }
                }
                return super.embed(texts);
            }
        };
        try (var kb = open(model); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var doc = kb.add("test.md", HOTEL.getBytes(UTF_8));
            var request = pool.submit(() -> kb.retrieve(ASK, 1, null, "vector"));
            assertTrue(started.await(3, TimeUnit.SECONDS));
            kb.add(doc.name(), "高铁".getBytes(UTF_8));
            resume.countDown();
            var result = request.get(5, TimeUnit.SECONDS);
            assertEquals("vector", result.trace().recall().used());
            assertTrue(result.hits().isEmpty());
        } finally { resume.countDown(); }
    }

    @Test
    void mysqlModeRestoresVectorsAndCascadesRevisionUpdates() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        var model = new FakeModel();
        try (var kb = new KnowledgeBase(new JdbcSegments(url, "sa", ""), new ParentCache.Local(), model, .4)) {
            kb.add("文档.md", HOTEL.getBytes(UTF_8));
            assertEquals(1, kb.retrieve(ASK, 2, null, "vector").hits().size());
        }
        try (var kb = new KnowledgeBase(new JdbcSegments(url, "sa", ""), new ParentCache.Local(), model, .4)) {
            var doc = kb.list().getFirst();
            assertEquals(1, kb.retrieve(ASK, 2, null, "vector").hits().size());
            assertEquals(1, model.batches.size());
            model.id = "changed";
            assertEquals(1, kb.retrieve(ASK, 2, null, "vector").hits().size());
            assertEquals(2, model.batches.size());
            kb.add(doc.name(), "高铁".getBytes(UTF_8));
            assertTrue(kb.retrieve(ASK, 2, null, "vector").hits().isEmpty());
            assertTrue(kb.delete(doc.id()));
        }
        try (var conn = DriverManager.getConnection(url, "sa", ""); var st = conn.createStatement();
             var rows = st.executeQuery("SELECT COUNT(*) FROM knowledge_vector")) {
            assertTrue(rows.next());
            assertEquals(0, rows.getInt(1));
        }
    }
}
