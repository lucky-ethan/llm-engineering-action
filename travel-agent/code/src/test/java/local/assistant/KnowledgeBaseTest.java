package local.assistant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class KnowledgeBaseTest {
    @TempDir Path directory;

    @Test
    void ranksChineseHeadingsAndPreservesSources() throws IOException {
        var kb = new KnowledgeBase(directory);
        var doc = kb.add("差旅指南.md", """
                # 公司差旅
                ## 北京住宿
                每晚 500 元。
                ## 上海住宿
                每晚 550 元，请通过 TripDesk 申请。
                """.getBytes(UTF_8));
        assertEquals(2, doc.chunks());
        var hits = kb.search("请问上海住宿标准是多少？", 1);
        assertEquals(1, hits.size());
        var hit = hits.getFirst();
        assertEquals(doc.id(), hit.id());
        assertEquals(doc.name(), hit.name());
        assertEquals(2, hit.section());
        assertTrue(hit.text().contains("# 公司差旅\n## 上海住宿\n每晚 550 元"));
        assertEquals(hit, kb.search("tripdesk", 3).getFirst());
        assertTrue(kb.search("月球引力是多少？", 3).isEmpty());
        assertTrue(kb.search("上海", 0).isEmpty());
    }

    @Test
    void longSectionRetainsItsHeadingAndBoundaryFacts() throws IOException {
        var kb = new KnowledgeBase(directory);
        String text = "# 交通指南\n" + "甲".repeat(699) + "跨城火车票可报销二等座。" + "乙".repeat(110);
        var doc = kb.add("交通.md", text.getBytes(UTF_8));
        assertEquals(2, doc.chunks());
        var hit = kb.search("跨城", 1).getFirst();
        assertEquals(2, hit.section());
        assertTrue(hit.text().startsWith("# 交通指南"));
        assertTrue(hit.text().contains("跨城火车票可报销二等座"));
    }

    @Test
    void replacesReindexesAndDeletesAcrossRestarts() throws IOException {
        var kb = new KnowledgeBase(directory);
        String name = "说明.TXT";
        var original = kb.add(name, "会议室在三楼".getBytes(UTF_8));
        assertThrows(IllegalArgumentException.class, () -> kb.add(name, new byte[0]));
        assertEquals(List.of(original), new KnowledgeBase(directory).list());
        assertEquals(original.id(), kb.add(name, "会议室临时搬到五楼".getBytes(UTF_8)).id());
        var restarted = new KnowledgeBase(directory);
        assertEquals(1, restarted.list().size());
        assertTrue(restarted.search("三楼", 1).isEmpty());
        assertEquals(1, restarted.search("五楼", 1).size());
        assertFalse(restarted.delete("../说明.TXT"));
        assertTrue(restarted.delete(original.id()));
        assertTrue(new KnowledgeBase(directory).list().isEmpty());
    }

    @Test
    void equivalentFilenamesReplaceTheSameFile() throws IOException {
        var kb = new KnowledgeBase(directory);
        var original = kb.add("café.md", "# 咖啡指南".getBytes(UTF_8));
        var updated = kb.add("cafe\u0301.md", "# 红茶指南".getBytes(UTF_8));
        assertEquals(original.id(), updated.id());
        assertEquals(1, kb.search("红茶", 1).size());
        assertTrue(kb.delete(original.id()));
        assertTrue(new KnowledgeBase(directory).list().isEmpty());
    }

    @Test
    void rejectsUnsafeInputWithoutPersistingIt() throws IOException {
        var kb = new KnowledgeBase(directory);
        byte[] valid = "有效文本".getBytes(UTF_8);
        for (String name : List.of("../evil.md", "folder/file.txt", "a\\b.md", ".hidden.md", "bad.pdf", "a\n.md")) {
            assertThrows(IllegalArgumentException.class, () -> kb.add(name, valid));
        }
        for (byte[] invalid : List.of(new byte[]{(byte) 0xff}, new byte[]{0, 1},
                " \n".getBytes(UTF_8), new byte[1024 * 1024 + 1])) {
            assertThrows(IllegalArgumentException.class, () -> kb.add("bad.md", invalid));
        }
        assertTrue(new KnowledgeBase(directory).list().isEmpty());
    }

    @Test
    void ignoresLinksAndRefusesToOverwriteThem() throws IOException {
        var source = Files.writeString(directory.resolve("other.dat"), "私人文档");
        Files.createSymbolicLink(directory.resolve("file.txt"), source);
        var kb = new KnowledgeBase(directory);
        assertTrue(kb.list().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> kb.add("file.txt", "替换内容".getBytes(UTF_8)));
        assertEquals("私人文档", Files.readString(source));
    }

    @Test
    void concurrentReplacementsLeaveOneConsistentVersion() throws Exception {
        var kb = new KnowledgeBase(directory);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var uploads = List.of("东门集合", "西门集合", "南门集合", "北门集合").stream()
                    .map(s -> pool.submit(() -> kb.add("地点.txt", s.getBytes(UTF_8)))).toList();
            for (var future : uploads) assertEquals("地点.txt", future.get().name());
        }
        assertEquals(1, kb.list().size());
        var hits = kb.search("集合", 10);
        assertEquals(1, hits.size());
        assertEquals(hits, new KnowledgeBase(directory).search("集合", 10));
    }
}
