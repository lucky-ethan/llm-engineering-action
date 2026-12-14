package local.assistant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class RerankerTest {
    @TempDir Path dir;

    interface Model extends Reranker {
        default Status status() { return new Status("test", true, true, true); }
    }

    private List<HybridRanker.Candidate> candidates(int n) {
        return IntStream.range(0, n).mapToObj(i ->
                new HybridRanker.Candidate(i, 100 - i, i + 1, (double) (100 - i), null, null, null)).toList();
    }

    @Test
    void scoresOnlyTheHeadWithStableTiesAndLeavesTheTailUnscored() {
        var ranked = candidates(15);
        Model model = (query, texts) -> {
            assertEquals("问题", query);
            assertEquals(12, texts.size());
            assertEquals("候选11", texts.getLast());
            double[] scores = new double[texts.size()];
            Arrays.fill(scores, -4);
            scores[11] = -1;
            return scores;
        };
        var result = Reranker.apply(model, null, "问题", ranked, i -> "候选" + i);
        assertTrue(result.trace().requested());
        assertTrue(result.trace().applied());
        assertEquals(12, result.trace().count());
        assertEquals(15, result.matches().size());
        var best = result.matches().getFirst();
        assertEquals(12, best.originalRank());
        assertEquals(1, best.finalRank());
        assertEquals(-1.0, best.logit());
        assertEquals(12, best.candidate().bm25Rank());
        assertEquals(1, result.matches().get(1).originalRank());
        assertEquals(11, result.matches().get(11).originalRank());
        assertEquals(13, result.matches().get(12).originalRank());
        assertNull(result.matches().get(12).logit());
        assertEquals(1, ranked.getFirst().bm25Rank());
    }

    @Test
    void disabledEmptyAndMissingModelsNeverInvokeInference() {
        Model never = (query, texts) -> fail("inference must be skipped");
        assertFalse(Reranker.apply(never, false, "q", candidates(1), i -> "x").trace().requested());
        var empty = Reranker.apply(never, true, "q", candidates(0), i -> "x");
        assertFalse(empty.trace().applied());
        assertNull(empty.trace().warning());
        assertNull(Reranker.apply(null, null, "q", candidates(1), i -> "x").trace().warning());
        assertNotNull(Reranker.apply(null, true, "q", candidates(1), i -> "x").trace().warning());
    }

    @Test
    void invalidModelResultsKeepAllCandidatesAndNeverExposeModelExceptions() {
        for (Model model : List.<Model>of((q, t) -> null, (q, t) -> new double[]{0},
                (q, t) -> new double[]{0, Double.NaN}, (q, t) -> new double[]{Double.NEGATIVE_INFINITY, 0},
                (q, t) -> { throw new IOException("private text"); },
                (q, t) -> { throw new IllegalArgumentException("private text"); },
                (q, t) -> { throw new UnsatisfiedLinkError("private text"); })) {
            var original = candidates(2);
            var result = Reranker.apply(model, true, "q", original, i -> "x");
            assertFalse(result.trace().applied());
            assertFalse(result.trace().warning().contains("private text"));
            assertEquals(original, result.matches().stream().map(Reranker.Ranked::candidate).toList());
            assertTrue(result.matches().stream().allMatch(r -> r.logit() == null && r.originalRank() == r.finalRank()));
        }
    }

    @Test
    void corruptedFilesAreRejectedBeforeLoadingNativeLibraries() throws IOException {
        try (var model = new OnnxReranker(dir, true)) {
            assertFalse(model.status().available());
            Files.writeString(dir.resolve("tokenizer.json"), "{}");
            Files.writeString(dir.resolve("model_int8.onnx"), "incomplete");
            var result = Reranker.apply(model, true, "q", candidates(1), i -> "x");
            assertFalse(result.trace().applied());
            assertNotNull(result.trace().warning());
            assertFalse(model.status().loaded());
            assertFalse(model.status().message().isEmpty());
        }
    }

    @Test
    void rerankingHappensBeforeTheParentLimitAndOnlySeesSelectedChildren() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Model model = (query, texts) -> {
            calls.incrementAndGet();
            assertEquals(2, texts.size());
            assertTrue(texts.stream().noneMatch(t -> t.contains("私有段落")));
            assertTrue(texts.getFirst().contains("标准"));
            assertTrue(texts.getLast().contains("凭证"));
            return new double[]{-5, 3};
        };
        try (var kb = new KnowledgeBase(new FileSegments(dir), new ParentCache.Local(),
                new VectorIndexTest.FakeModel(), .4, null, model)) {
            kb.add("hidden.md", "宾馆私有段落".getBytes(UTF_8));
            var doc = kb.add("policy.md", "# 宾馆标准\n宾馆宾馆宾馆\n# 提交凭证\n宾馆发票".getBytes(UTF_8));
            var first = kb.retrieve("宾馆", 1, doc.id(), "hybrid", false);
            assertTrue(first.hits().getFirst().text().contains("标准"));
            assertEquals(0, calls.get());
            var next = kb.retrieve("宾馆", 1, doc.id(), "hybrid", true);
            assertEquals(1, calls.get());
            assertEquals(1, next.hits().size());
            assertTrue(next.hits().getFirst().text().contains("凭证"));
            assertEquals(1, next.trace().l3Reads());
            var m = next.trace().matches().getFirst();
            assertEquals(2, m.originalRank());
            assertEquals(1, m.finalRank());
            assertEquals(3.0, m.rerankScore());
            assertEquals(2.0 / 62, m.rrfScore(), 1e-10);
            assertEquals(m.rrfScore(), m.score());
            assertEquals(1, kb.retrieve("宾馆", 1, doc.id(), "bm25", true).trace().l2Hits());
        }
    }

    @Test
    void documentChangesDuringRerankDoNotBlockUploadsOrReturnStaleCitations() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), resume = new CountDownLatch(1);
        Model model = (query, texts) -> {
            entered.countDown();
            try { assertTrue(resume.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException e) { throw new IOException(e); }
            return new double[texts.size()];
        };
        try (var kb = new KnowledgeBase(new FileSegments(dir), new ParentCache.Local(), null, .4, null, model);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var old = kb.add("test.md", "住宿上限 100 元".getBytes(UTF_8));
            var result = pool.submit(() -> kb.retrieve("住宿", 1, old.id(), "bm25", true));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var next = kb.add(old.name(), "住宿上限 200 元".getBytes(UTF_8));
            resume.countDown();
            var response = result.get(4, TimeUnit.SECONDS);
            assertTrue(response.trace().rerank().applied());
            assertTrue(response.hits().getFirst().text().contains("200"));
            assertEquals(next.version(), response.trace().matches().getFirst().version());
        } finally { resume.countDown(); }
    }
}
