package local.assistant;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.sql.DriverManager;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class JdbcSegmentsTest {
    private final String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
    private final ParentCache.Local cache = new ParentCache.Local();

    private KnowledgeBase open() throws IOException {
        return new KnowledgeBase(new JdbcSegments(url, "sa", ""), cache);
    }

    @Test
    void databaseRestoresIndexAndCascadesRemoval() throws Exception {
        String text = "# 预算\n会议在三楼。\n## 交通\n西门乘车。";
        KnowledgeBase.Doc doc;
        try (var kb = open()) {
            doc = kb.add("差旅📙.md", text.getBytes(UTF_8));
            assertEquals(2, doc.parents());
            assertEquals("mysql", kb.retrieve("西门", 1, null).trace().store());
        }
        try (var kb = open()) {
            assertEquals(doc, kb.list().getFirst());
            assertTrue(kb.search("会议", 1).getFirst().text().contains("三楼"));
            var replacement = kb.add(doc.name(), "会议改在四楼".getBytes(UTF_8));
            assertNotEquals(replacement.version(), doc.version());
            assertTrue(kb.search("西门", 1).isEmpty());
            assertEquals("会议改在四楼", kb.search("会议", 1).getFirst().text());
            kb.delete(doc.id());
        }
        try (var conn = DriverManager.getConnection(url, "sa", "");
             var statement = conn.createStatement();
             var rows = statement.executeQuery("SELECT COUNT(*) FROM knowledge_segment")) {
            assertTrue(rows.next());
            assertEquals(0, rows.getInt(1));
        }
        try (var kb = open()) {
            assertTrue(kb.list().isEmpty());
        }
    }

    @Test
    void failedSecondInsertRollsBackThePreviousDocumentAndAllParents() throws Exception {
        try (var kb = open(); var conn = DriverManager.getConnection(url, "sa", "");
             var statement = conn.createStatement()) {
            var doc = kb.add("出差.txt", "第一版原文".getBytes(UTF_8));
            statement.execute("ALTER TABLE knowledge_segment ADD CONSTRAINT simulate_failure CHECK(parent_no=1)");
            assertThrows(IOException.class, () -> kb.add(doc.name(), "# 第二版\n下一章\n## 出行\n条款".getBytes(UTF_8)));
            assertEquals(doc, kb.list().getFirst());
            assertEquals("第一版原文", kb.search("原文", 1).getFirst().text());
        }
        try (var kb = open()) {
            assertEquals("第一版原文", kb.search("第一版", 1).getFirst().text());
            assertTrue(kb.search("第二版", 1).isEmpty());
        }
    }
}
