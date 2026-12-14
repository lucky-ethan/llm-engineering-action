package local.assistant;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SegmentsTest {
    @Test
    void headingBoundariesAndCodeFencesSurviveLongUnicodeText() {
        String block = "~~~python\n# 模拟标题\n" + "print('飞机🛫')\n".repeat(70) + "~~~";
        String text = "# 华东\n## 差旅制度\n" + "字".repeat(479) + "🛫" + "🏨".repeat(356)
                + "\n" + block + "\n" + "每日返程".repeat(500) + "\n## 报销\n附原始凭证。";
        var parts = new Segments(text);
        assertTrue(parts.parents().size() > 2);
        assertEquals("# 华东\n## 报销\n附原始凭证。", parts.parents().getLast().text(text));
        assertTrue(parts.children().stream().anyMatch(c -> c.text(text).contains(block)));
        for (var child : parts.children()) {
            assertTrue(child.from() < child.to());
            assertFalse(Character.isLowSurrogate(text.charAt(child.from())));
            assertFalse(Character.isHighSurrogate(text.charAt(child.to() - 1)));
            var parent = child.parent().text(text);
            assertEquals(child.text(text), parent.substring(child.startInParent(), child.endInParent()));
            assertFalse(parent.contains("## 差旅制度") && parent.contains("## 报销"));
        }
    }

    @Test
    void veryLongCodeAndSentenceWindowsCoverEntireInputWithoutGaps() {
        for (String text : new String[]{
                "```java\n" + "int age = 42;\n".repeat(1200) + "```",
                "📗".repeat(2200) + "附注。" + "跨章节说明。".repeat(150),
                "无标点段落".repeat(7500)}) {
            var parts = new Segments(text);
            int end = 0;
            for (var parent : parts.parents()) {
                assertTrue(parent.start() <= end);
                assertTrue(parent.end() > end);
                assertTrue(parent.end() - parent.start() <= 1500);
                end = parent.end();
                var siblings = parts.children().stream().filter(c -> c.parent().equals(parent)).toList();
                int last = parent.start();
                for (int i = 0; i < siblings.size(); i++) {
                    var child = siblings.get(i);
                    assertEquals(i + 1, child.index());
                    assertEquals(siblings.size(), child.total());
                    assertTrue(child.from() <= last);
                    assertTrue(child.to() > last);
                    last = child.to();
                }
                assertEquals(parent.end(), last);
            }
            assertEquals(text.length(), end);
        }
    }
}
