package local.assistant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.exceptions.JedisConnectionException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class ParentRetrievalTest {
    @TempDir Path directory;
    private final AtomicLong time = new AtomicLong();
    private static final String TEXT = "# 极光会务\n签到地点为礼堂。" + "甲".repeat(511)
            + "下午讨论行程。" + "乙".repeat(490) + "返程时在东门乘车。";
    private static final String QUERY = "极光会务";

    @Test
    void coldWarmAndExpiredLookupsCoalesceSiblings() throws IOException {
        var kb = new KnowledgeBase(new FileSegments(directory), new ParentCache.Local(time::get));
        var doc = kb.add("极光.md", TEXT.getBytes(UTF_8));
        assertEquals(1, doc.parents());
        assertEquals(3, doc.chunks());
        var cold = kb.retrieve(QUERY, 3, null);
        assertEquals(1, cold.hits().size());
        assertEquals(TEXT, cold.hits().getFirst().text());
        assertEquals(3, cold.trace().matches().size());
        assertEquals(1, cold.trace().l3Reads());
        assertEquals(2, cold.trace().l1Hits());
        assertEquals(0, cold.trace().l2Hits());
        assertEquals(List.of("L3", "L1", "L1"), cold.trace().matches().stream().map(KnowledgeBase.Match::layer).toList());
        assertEquals(1, cold.trace().matches().stream().map(KnowledgeBase.Match::parentChunkId).distinct().count());
        time.set(TimeUnit.SECONDS.toNanos(29));
        var warm = kb.retrieve(QUERY, 3, null);
        assertEquals(cold.hits(), warm.hits());
        assertEquals(1, warm.trace().l2Hits());
        assertEquals(2, warm.trace().l1Hits());
        assertEquals(0, warm.trace().l3Reads());
        // Hitting L2 at t=29 must not extend its 30-second lifetime.
        time.set(TimeUnit.SECONDS.toNanos(30));
        assertEquals(1, kb.retrieve(QUERY, 3, null).trace().l3Reads());
    }

    @Test
    void singleMiddleMatchIncludesBothSiblingsAndRetainsRange() throws IOException {
        var kb = new KnowledgeBase(directory);
        kb.add("会务.md", TEXT.getBytes(UTF_8));
        var result = kb.retrieve("讨论", 3, null);
        var match = result.trace().matches().getFirst();
        assertEquals(1, result.trace().matches().size());
        assertEquals(2, match.siblingIndex());
        assertEquals(3, match.siblingCount());
        assertTrue(TEXT.substring(match.start(), match.end()).contains("下午讨论行程"));
        assertEquals(TEXT, result.hits().getFirst().text());
    }

    @Test
    void duplicateNameSwitchesRevisionAndInvalidatesTheOldCacheKey() throws IOException {
        var shared = new ParentCache.Local();
        var kb = new KnowledgeBase(new FileSegments(directory), shared);
        var doc = kb.add("会务.md", TEXT.getBytes(UTF_8));
        String key = kb.retrieve(QUERY, 3, null).trace().matches().getFirst().parentChunkId();
        assertEquals(TEXT, shared.get(key));
        assertThrows(IllegalArgumentException.class, () -> kb.add("会务.md", new byte[0]));
        assertEquals(TEXT, shared.get(key));
        var updated = kb.add("会务.md", "极光会务在西门集合".getBytes(UTF_8));
        assertEquals(doc.id(), updated.id());
        assertNotEquals(doc.version(), updated.version());
        assertNull(shared.get(key));
        var newHit = kb.retrieve(QUERY, 3, doc.id());
        String newKey = newHit.trace().matches().getFirst().parentChunkId();
        assertNotEquals(key, newKey);
        assertEquals(1, newHit.trace().l3Reads());
        assertEquals("极光会务在西门集合", newHit.hits().getFirst().text());
        assertTrue(kb.delete(doc.id()));
        assertNull(shared.get(newKey));
        assertTrue(kb.search(QUERY, 3).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> kb.retrieve(QUERY, 3, doc.id()));
    }

    @Test
    void limitIsAppliedToParentsAndScopeNeverLeaksOtherFiles() throws IOException {
        var kb = new KnowledgeBase(directory);
        var first = kb.add("甲.md", TEXT.getBytes(UTF_8));
        var second = kb.add("乙.md", "极光会务于南门签到".getBytes(UTF_8));
        assertEquals(2, kb.retrieve(QUERY, 2, null).hits().size());
        assertEquals(1, kb.retrieve(QUERY, 1, null).hits().size());
        var filtered = kb.retrieve(QUERY, 2, second.id());
        assertEquals(1, filtered.hits().size());
        assertEquals(second.id(), filtered.hits().getFirst().id());
        assertTrue(kb.retrieve("南门", 2, first.id()).hits().isEmpty());
    }

    @Test
    void concurrentColdQueriesLoadOneParentOnce() throws Exception {
        var kb = new KnowledgeBase(directory);
        kb.add("会务.md", TEXT.getBytes(UTF_8));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var queries = IntStream.range(0, 18).mapToObj(i -> pool.submit(() -> {
                start.await();
                return kb.retrieve(QUERY, 3, null);
            })).toList();
            start.countDown();
            int fromStore = 0;
            for (var request : queries) {
                var result = request.get(10, TimeUnit.SECONDS);
                assertEquals(TEXT, result.hits().getFirst().text());
                assertEquals(2, result.trace().l1Hits());
                fromStore += result.trace().l3Reads();
            }
            assertEquals(1, fromStore);
        }
    }

    @Test
    void missingParentIsNegativelyCachedWhileStorageErrorsAreNot() throws IOException {
        var kb = new KnowledgeBase(new FileSegments(directory), new ParentCache.Local(time::get));
        kb.add("会务.md", TEXT.getBytes(UTF_8));
        var path = directory.resolve("会务.md");
        Files.writeString(path, "变动");
        assertThrows(IOException.class, () -> kb.retrieve(QUERY, 3, null));
        Files.delete(path);
        var missing = kb.retrieve(QUERY, 3, null);
        assertTrue(missing.hits().isEmpty());
        assertEquals(1, missing.trace().missing());
        assertEquals(1, missing.trace().l3Reads());
        assertEquals(0, kb.retrieve(QUERY, 3, null).trace().l3Reads());
        Files.writeString(path, TEXT);
        time.set(TimeUnit.SECONDS.toNanos(31));
        assertEquals(TEXT, kb.search(QUERY, 3).getFirst().text());
    }

    @Test
    void redisOutageFallsThroughWithoutBreakingUploadAndDelete() throws IOException {
        ParentCache.Shared outage = new ParentCache.Shared() {
            public String name() { return "redis"; }
            public String get(String key) { throw new JedisConnectionException("offline"); }
            public void put(String key, String value) { fail("do not retry Redis during one query"); }
            public void evict(List<String> keys) { throw new JedisConnectionException("offline"); }
        };
        var kb = new KnowledgeBase(new FileSegments(directory), outage);
        var doc = kb.add("会务.md", TEXT.getBytes(UTF_8));
        var result = kb.retrieve(QUERY, 3, null);
        assertEquals(TEXT, result.hits().getFirst().text());
        assertTrue(result.trace().cacheUnavailable());
        assertEquals(1, result.trace().l3Reads());
        assertEquals(2, result.trace().l1Hits());
        assertTrue(kb.delete(doc.id()));
    }

    @Test
    void fencesStayWholeAndIgnoreMarkdownLookingComments() throws IOException {
        String code = "```python\n# 内部标题\n" + "print('预算')\n".repeat(50) + "```";
        String document = "# 费用\n" + "甲".repeat(345) + "\n" + code + "\n正文结尾";
        var kb = new KnowledgeBase(directory);
        kb.add("手册.md", document.getBytes(UTF_8));
        var result = kb.retrieve("内部标题", 3, null);
        var match = result.trace().matches().getFirst();
        assertEquals(document, result.hits().getFirst().text());
        assertTrue(document.substring(match.start(), match.end()).contains(code));
    }
}
