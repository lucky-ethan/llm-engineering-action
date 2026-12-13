package local.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import local.assistant.Assistant.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class TokenGovernanceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final PromptSizer sizes = new PromptSizer();

    private ContextPlan plan(boolean fold, boolean compact, boolean seen, boolean reload) {
        return new ContextPlan(new ContextPlan.Options(fold, compact, true, null, seen, reload), sizes, 2400);
    }

    @Test
    void stablePrefixPrecedesIndependentBeijingTimeAcrossMidnight() {
        Clock clock = Clock.fixed(Instant.parse("2026-11-01T15:59:00Z"), ZoneId.of("Asia/Shanghai"));
        var context = plan(true, true, false, false);
        var first = context.prefix("静态说明", clock);
        var second = context.prefix("静态说明", Clock.offset(clock, Duration.ofMinutes(1)));
        assertEquals(new Message("system", "静态说明"), first.getFirst());
        assertEquals(first.getFirst(), second.getFirst());
        assertEquals(new Message("system", "当前时间（北京时间） 2026-11-01 星期日 23:59"), first.get(1));
        assertEquals(new Message("system", "当前时间（北京时间） 2026-11-02 星期一 00:00"), second.get(1));
        assertFalse(context.trace().stablePrefix(), "No actual chat call yet");
    }

    @Test
    void foldsOnlyASeenBuiltInGuideAndCanReloadItExactly() {
        var original = new ArrayList<>();
        var initial = plan(true, true, false, false);
        initial.addGuide(original, "你好");
        assertTrue(original.isEmpty());
        initial.addGuide(original, "请规划从上海出发的行程");
        var full = (Message) original.getFirst();
        assertTrue(full.content().startsWith("# 行程规划指南"));
        assertEquals("loaded", initial.trace().skill().action());

        var folded = plan(true, true, true, false);
        var view = new ArrayList<>();
        folded.addGuide(view, "继续");
        assertTrue(folded.folded());
        assertTrue(view.toString().contains("load_trip_guide"));
        assertTrue(folded.trace().skill().after() < folded.trace().skill().before());
        assertEquals(full.content(), folded.reload());
        assertFalse(folded.folded());

        for (var ctx : List.of(plan(false, true, true, false), plan(true, true, true, true))) {
            view.clear();
            ctx.addGuide(view, "继续");
            assertEquals(original, view);
        }
        view.clear();
        folded.addGuide(view, "请重读行程规划指南");
        assertEquals("reloaded", folded.trace().skill().action());
        assertEquals(original, view);
    }

    @Test
    void removesOnlyEmptyOrEquivalentToolFieldsAndPreservesZeroAndFalse() throws Exception {
        var results = new ToolResults(json);
        var payload = json.readTree("""
                {"content":[{"type":"text","text":"{\\"price\\":0,\\"available\\":false}"}],
                 "structuredContent":{"available":false,"price":0,"remark":""},
                 "other":[{},null,0,false,"  ",[],{"nested":["",{},{"note":null}]}],
                 "fare":{"price":0,"note":" ","available":false,"tags":[]}}
                """);
        var original = payload.deepCopy();
        var cleaned = results.compact(payload);
        assertEquals(original, payload);
        assertFalse(cleaned.has("structuredContent"));
        assertEquals(json.readTree("[0,false]"), cleaned.get("other"));
        assertEquals(json.readTree("{\"price\":0,\"available\":false}"), cleaned.get("fare"));
        for (var content : List.of("{}", "{\"price\":0} 后续文字", "免费", "{\"price\":80}")) {
            var incomplete = json.createObjectNode().put("content", content);
            incomplete.putObject("structuredContent").put("price", 0);
            assertTrue(results.compact(incomplete).has("structuredContent"));
        }
    }

    @Test
    void evidenceKeepsCitationNumbersAndUntouchedOriginalHits() throws Exception {
        var results = new ToolResults(json);
        String name = "华东地区差旅管理办法（示例文件）.md";
        String excerpt = "上海住宿不超过每晚 500 元，申请后可以调整。";
        var hits = List.of(new KnowledgeBase.Hit("a", name, 1, excerpt),
                new KnowledgeBase.Hit("a", name, 2, "免费改签。"),
                new KnowledgeBase.Hit("b", "不同文件.md", 1, excerpt));
        var disabled = plan(true, false, false, false);
        var original = results.evidence(hits, disabled);
        var ctx = plan(true, true, false, false);
        var compacted = json.readTree(results.evidence(hits, ctx));
        assertEquals(3, compacted.size());
        assertEquals(2, compacted.at("/1/序号").asInt());
        assertEquals(1, compacted.at("/1/文件同序号").asInt());
        assertEquals("免费改签。", compacted.at("/1/原文").asText());
        assertEquals(1, compacted.at("/2/原文同序号").asInt());
        assertEquals("不同文件.md", compacted.at("/2/文件").asText());
        assertTrue(ctx.tools.after() < ctx.tools.before());
        assertEquals("disabled", disabled.tools.action());
        assertEquals(original, results.evidence(hits, disabled));
        assertEquals(excerpt, hits.getLast().text());
    }

    @Test
    void hardWindowRetainsExplicitLimitsAndWillNotSilentlyDropTheLatestTurn() {
        var reducer = new HistoryReducer(null, json);
        var ctx = plan(true, true, false, false);
        var raw = List.of(new Message("user", "不要坐飞机。上限 480 元。"),
                new Message("assistant", "额外建议。".repeat(80)),
                new Message("user", "最近的要求"), new Message("assistant", "最近的回答"));
        var view = reducer.fit(raw, 80, ctx);
        assertEquals("window", ctx.history.action());
        assertEquals(raw.subList(2, 4), view.subList(1, 3));
        assertTrue(view.getFirst().content().contains("480 元"));
        assertTrue(view.getFirst().content().contains("不要坐飞机"));
        assertFalse(ctx.warnings.isEmpty());
        assertThrows(IllegalArgumentException.class, () -> reducer.fit(raw, 15, ctx));
        assertThrows(IllegalArgumentException.class, () -> reducer.fit(List.of(), -1, ctx));
    }

    @Test
    void missingOrMismatchedTokenizerFallsBackToLabeledTextEstimate(@TempDir Path temp) throws Exception {
        var invalid = Files.writeString(temp.resolve("tokenizer.json"), "{}");
        for (String model : List.of("other:9b", "qwen3.5:9b")) {
            try (var sizer = new PromptSizer(model, invalid)) {
                assertEquals("heuristic", sizer.name());
                assertEquals(0, sizer.count(""));
                assertTrue(sizer.count("你好 Ollama 🌻") > 0);
            }
        }
    }

    @Test
    void concurrentCountersKeepSummariesAsASubsetAndIndexingSeparate() throws Exception {
        var usage = new TokenUsage();
        var terminal = json.readTree("{\"prompt_eval_count\":42,\"eval_count\":5}");
        var stages = List.of("chat", "followup", "summary", "embedding", "index");
        IntStream.range(0, 500).parallel().forEach(i -> {
            try (var sample = usage.new Sample(stages.get(i % stages.size()), "model", null)) {
                sample.finish(terminal);
            }
        });
        var snapshot = usage.snapshot();
        assertEquals(300, snapshot.chat().calls());
        assertEquals(300 * 47, snapshot.chat().totalTokens());
        assertEquals(100 * 47, snapshot.summaries().totalTokens());
        assertEquals(100 * 42, snapshot.embeddings().totalTokens());
        assertEquals(100 * 42, snapshot.indexing().totalTokens());
    }
}
