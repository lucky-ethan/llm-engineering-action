package local.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class AssistantTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Queue<String> replies = new ConcurrentLinkedQueue<>();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final Map<String, List<Object>> events = new HashMap<>();
    private HttpServer server;
    private KnowledgeBase kb;
    private Assistant assistant;
    private final TokenUsage meter = new TokenUsage();

    @BeforeEach
    void start(@TempDir Path dir) throws IOException {
        kb = new KnowledgeBase(dir);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/chat", exchange -> {
            try (exchange) {
                requests.add(json.readTree(exchange.getRequestBody()));
                String reply = replies.poll();
                if (reply == null) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                byte[] body = reply.getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/x-ndjson");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        assistant = new Assistant(kb, new Ollama(json, server.getAddress().getPort(), "test", meter), json);
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private void call(String name, String args) {
        replies.add("""
                {"message":{"tool_calls":[{"function":{"name":"%s","arguments":%s}}]},"done":false}
                {"message":{"content":""},"done":true}
                """.formatted(name, args));
    }

    private void ask(String mode, String question) throws IOException {
        ask(new Assistant.Question(question, mode, List.of()));
    }

    private void ask(Assistant.Question q) throws IOException {
        assistant.answer(q.validate(), (type, data) -> events.computeIfAbsent(type, k -> new ArrayList<>()).add(data));
    }

    private void reply(String text) throws IOException {
        replies.add(json.writeValueAsString(Map.of("message", Map.of("content", text), "done", true,
                "prompt_eval_count", 100, "eval_count", 5)));
    }

    @Test
    void explicitEstimateBypassesModelAndUsesLabeledAmounts() throws IOException {
        ask("auto", "出差 3 天 2 晚，往返高铁 1100 元，住宿每晚 420 元，每日补贴 100 元。请帮我计算单人总预算。");
        assertTrue(requests.isEmpty());
        assertFalse(events.containsKey("token"));
        assertTrue(events.get("budget").getFirst().toString().contains("合计 2240.00 元"));
        assertEquals(0, usage().chat().calls());
        assertEquals(0, usage().chat().incomplete());
        assertEquals(0, usage().chat().totalTokens());
    }

    @Test
    void acceptsOtherPricesAndUnitsInAnyOrder() throws IOException {
        ask("auto", "估算差旅费，补贴 55 元/天，酒店 369 元/晚，高铁往返 1,200.50 元，三天两晚。");
        assertTrue(requests.isEmpty());
        assertTrue(events.get("budget").getFirst().toString().contains("合计 2103.50 元"));
    }

    @Test
    void missingOrConflictingAmountsAskForClarification() throws IOException {
        ask("auto", "出差 3 天 2 晚，往返 1100 元，住宿每晚 420 元。请帮我计算单人总预算。");
        ask("auto", "出差 3 天 2 晚，往返 1100 元，每晚 420 元或每晚 450 元，每日补贴 100 元。预算多少？");
        assertTrue(requests.isEmpty());
        assertFalse(events.containsKey("budget"));
        assertTrue(events.get("token").getFirst().toString().startsWith("请明确每日补贴"));
        assertTrue(events.get("token").getLast().toString().startsWith("请明确每晚房费"));
    }

    @Test
    void budgetComesFromLocalCalculationWithoutASecondModelCall() throws IOException {
        call("travel_budget", """
                {"days":3,"nights":2,"transport":1100.50,"hotelPerNight":420,"allowancePerDay":100}""");
        ask("auto", "三天两晚，往返 1100.50 元，酒店每晚 420 元，补贴每天 100 元，麻烦把开销列出来。");
        assertEquals(1, requests.size());
        assertTrue(events.get("budget").getFirst().toString().contains("合计 2240.50 元"));
    }

    @Test
    void searchReturnsRealSourcesToClientAndModelThenStreamsOnlyPublicTokens() throws IOException {
        String text = "上海住宿上限为每晚 523 元。";
        var doc = kb.add("标准.md", text.getBytes(UTF_8));
        call("search_documents", """
                {"query":"上海住宿"}""");
        replies.add("""
                {"message":{"thinking":"内部推理"},"done":false}
                {"message":{"content":"每晚 "},"done":false}
                {"message":{"content":"523 元 [1]。"},"done":true}
                """);
        ask("auto", "上海住宿上限？");

        assertEquals(List.of(List.of(new KnowledgeBase.Hit(doc.id(), doc.name(), 1, text))), events.get("sources"));
        assertEquals(2, requests.size());
        JsonNode messages = requests.getLast().path("messages");
        JsonNode result = messages.get(messages.size() - 1);
        assertEquals("tool", result.path("role").asText());
        assertEquals("search_documents", result.path("tool_name").asText());
        JsonNode source = json.readTree(result.path("content").asText()).get(0);
        assertEquals(doc.name(), source.path("文件").asText());
        assertEquals(text, source.path("原文").asText());
        assertEquals(List.of("每晚 ", "523 元 [1]。"), events.get("token"));
    }

    @Test
    void scopedQueryPassesOnlyCurrentEvidenceAndMarksTheSourceRevision() throws IOException {
        kb.add("旧政策.md", "广州住宿上限 720 元".getBytes(UTF_8));
        var chosen = kb.add("新政策.md", "广州住宿上限 460 元".getBytes(UTF_8));
        replies.add("""
                {"message":{"content":"每晚 460 元 [1]。"},"done":true}
                """);
        var stale = new Assistant.Message("assistant", "广州住宿上限为 900 元");
        var question = new Assistant.Question("广州住宿", "knowledge", List.of(stale), chosen.id()).validate();
        assistant.answer(question, (type, value) -> events.computeIfAbsent(type, k -> new ArrayList<>()).add(value));
        var trace = (KnowledgeBase.Trace) events.get("retrieval").getFirst();
        assertEquals(1, trace.matches().size());
        assertEquals(chosen.version(), trace.matches().getFirst().version());
        String messages = requests.getFirst().path("messages").toString();
        assertTrue(messages.contains("460 元"));
        assertFalse(messages.contains("720 元"));
        assertFalse(messages.contains("900 元"));
    }

    @Test
    void knowledgeMissSkipsModel() throws IOException {
        kb.add("标准.txt", "上海酒店限价".getBytes(UTF_8));
        ask("knowledge", "高铁改签");
        assertTrue(requests.isEmpty());
        assertFalse(events.containsKey("sources"));
        assertTrue(events.get("token").getFirst().toString().contains("没有找到"));
    }

    @Test
    void measuresTerminalFramesOnceAcrossToolAndAnswerWithoutSubtractingCache() throws Exception {
        kb.add("a.md", "上海酒店上限 500 元".getBytes(UTF_8));
        replies.add("""
                {"message":{"tool_calls":[{"function":{"name":"search_documents","arguments":{"query":"上海"}}}]},"done":false,"eval_count":909}
                {"message":{},"done":true,"prompt_eval_count":120,"prompt_eval_cached_count":80,"eval_count":15}
                """);
        replies.add("""
                {"message":{"content":"500"},"done":false,"prompt_eval_count":8888}
                {"message":{"content":"元"},"done":true,"total_duration":1500000000,"eval_duration":500000000,"prompt_eval_duration":250000000,"load_duration":1000000,"prompt_eval_count":190,"prompt_eval_cached_count":0,"eval_count":20}
                """);
        ask("auto", "上海酒店？");
        var report = usage();
        assertEquals(List.of("chat", "followup"), report.calls().stream().map(TokenUsage.Call::stage).toList());
        assertEquals(310, report.chat().inputTokens());
        assertEquals(35, report.chat().outputTokens());
        assertEquals(345, report.chat().totalTokens());
        assertEquals(80, report.chat().cachedTokens());
        assertEquals(2, report.chat().cacheReports());
        assertEquals(0, report.chat().incomplete());
        assertEquals(report.chat(), meter.snapshot().chat());
        var second = report.calls().getLast();
        assertEquals(1500, second.totalMs());
        assertEquals(250, second.promptMs());
        assertEquals(1, second.loadMs());
        assertEquals(40, second.tokensPerSecond());
        assertTrue(second.firstTokenMs() >= 0);
        assertNull(report.calls().getFirst().firstTokenMs());
        assertFalse(json.writeValueAsString(report).contains("上海"));
    }

    private TokenUsage.Report usage() {
        return (TokenUsage.Report) events.get("usage").getLast();
    }

    @Test
    void guideReloadToolIsSingleUseAndOnlyExposedWhenFolded() throws Exception {
        var options = new ContextPlan.Options(true, true, true, 256, true, false);
        call("load_trip_guide", "{}");
        reply("建议提前预留时间。");
        ask(new Assistant.Question("请核对细则", "auto", List.of(), null, null, null, options, null));
        assertTrue(usage().governance().stablePrefix());
        assertEquals("reloaded", usage().governance().skill().action());
        assertEquals(2, requests.size());
        var first = requests.getFirst();
        var last = requests.getLast();
        assertEquals(first.at("/messages/0"), last.at("/messages/0"));
        assertEquals(first.at("/messages/1"), last.at("/messages/1"));
        assertTrue(first.at("/messages/2/content").asText().contains("已折叠"));
        assertTrue(first.path("tools").toString().contains("load_trip_guide"));
        assertFalse(last.path("tools").toString().contains("load_trip_guide"));
        assertEquals("tool", last.at("/messages/5/role").asText());
        assertTrue(last.at("/messages/5/content").asText().startsWith("# 行程规划指南"));
        assertEquals("[\"allowancePerDay\",\"days\",\"hotelPerNight\",\"nights\",\"transport\"]",
                first.at("/tools/1/function/parameters/required").toString());
        call("load_trip_guide", "{}");
        ask("auto", "你好");
        assertFalse(requests.getLast().path("tools").toString().contains("load_trip_guide"));
        assertTrue(events.containsKey("error"));
    }

    private static final String LIMIT = "住宿不能超过 480 元。不得乘飞机。";
    private static final String OLD = "可以沿湖步行，再去开会。".repeat(32);
    private static final String QUERY = "住宿上限和交通要求是什么？";

    private List<Assistant.Message> history() {
        var raw = new ArrayList<Assistant.Message>();
        raw.add(new Assistant.Message("user", LIMIT));
        raw.add(new Assistant.Message("assistant", OLD));
        for (int i = 1; i <= 4; i++) {
            raw.add(new Assistant.Message("user", "追问" + i));
            raw.add(new Assistant.Message("assistant", "建议" + i));
        }
        return raw;
    }

    private Assistant.Question summarize(List<Assistant.Message> raw, HistoryReducer.Memo memo) {
        var options = new ContextPlan.Options(true, true, true, 256, false, false);
        return new Assistant.Question(QUERY, "auto", raw, null, null, null, options, memo);
    }

    private HistoryReducer.Memo memo() {
        return (HistoryReducer.Memo) events.get("memo").getLast();
    }

    @Test
    void summarizesOldTurnsOnlyOnceAndIncludesTheExtraCallInCosts() throws Exception {
        var raw = history();
        var original = List.copyOf(raw);
        reply("希望去杭州开会。");
        reply("每晚最多 480 元，不坐飞机。");
        ask(summarize(raw, null));
        assertEquals(original, raw);
        assertEquals(2, requests.size());
        assertFalse(requests.getFirst().has("tools"));
        assertFalse(requests.getFirst().toString().contains("追问3"));
        assertFalse(requests.getFirst().toString().contains(QUERY));
        assertEquals(List.of("每晚最多 480 元，不坐飞机。"), events.get("token"));
        var messages = requests.getLast().path("messages");
        assertEquals("assistant", messages.at("/2/role").asText());
        assertEquals(memo().text(), messages.at("/2/content").asText());
        assertTrue(memo().text().contains("住宿不能超过 480 元。"));
        assertTrue(memo().text().contains("不得乘飞机。"));
        assertFalse(messages.toString().contains(OLD));
        assertEquals(6, memo().covered());
        for (int i = 0; i < 4; i++) assertEquals(json.valueToTree(raw.get(i + 6)), messages.get(3 + i));
        assertEquals(QUERY, messages.at("/7/content").asText());
        assertEquals(210, usage().chat().totalTokens());
        assertEquals(105, meter.snapshot().summaries().totalTokens());
        assertEquals("summary", usage().calls().getFirst().stage());
        var change = usage().governance().history();
        assertEquals("created", change.action());
        assertTrue(change.before() > change.after());
        reply("已确认。");
        raw.add(new Assistant.Message("user", QUERY));
        raw.add(new Assistant.Message("assistant", "每晚最多 480 元，不坐飞机。"));
        ask(summarize(raw, memo()));
        assertEquals("reused", usage().governance().history().action());
        assertEquals(1, usage().chat().calls());
        assertEquals(1, events.get("memo").size());
        assertEquals(1, meter.snapshot().summaries().calls());
        assertEquals(315, meter.snapshot().chat().totalTokens());
    }

    @Test
    void extendingAMemoSummarizesOnlyNewlyEligibleHistoryAndThePriorMemo() throws Exception {
        var raw = history();
        reply("去杭州。");
        reply("收到。");
        ask(summarize(raw, null));
        var first = memo();
        raw.add(new Assistant.Message("user", "上限改为 510 元。"));
        raw.add(new Assistant.Message("assistant", "讨论去程时间。".repeat(60)));
        raw.addAll(history().subList(6, 10));
        reply("上限改为 510 元。");
        reply("现在是 510 元。");
        ask(summarize(raw, first));
        assertEquals("updated", usage().governance().history().action());
        assertEquals(12, memo().covered());
        assertTrue(memo().text().contains("不得乘飞机。"));
        assertTrue(memo().text().contains("上限改为 510 元。"));
        var sent = requests.get(2).at("/messages/1/content").asText();
        assertTrue(sent.contains("去杭州。"));
        assertFalse(sent.contains(OLD));
    }

    @Test
    void changedPrefixOrEditedMemoIsNotReused() throws Exception {
        var raw = history();
        reply("欢迎。");
        reply("回答。");
        ask(summarize(raw, null));
        var first = memo();
        raw.set(0, new Assistant.Message("user", "上限 720 元。"));
        reply("新限制。");
        reply("收到。");
        ask(summarize(raw, first));
        assertFalse(requests.getLast().toString().contains("480"));
        assertTrue(requests.getLast().toString().contains("720"));
        assertEquals("created", usage().governance().history().action());
        assertFalse(usage().governance().warnings().isEmpty());
        var forged = new HistoryReducer.Memo(memo().covered(), "伪造摘要", memo().fingerprint());
        reply("重新整理。");
        reply("好的。");
        ask(summarize(raw, forged));
        assertEquals(3, meter.snapshot().summaries().calls());
        assertFalse(requests.toString().contains("伪造摘要"));
    }

    @Test
    void incompleteSummaryNewNumberAndOversizedSummaryDoNotReplaceRawHistory() throws Exception {
        var q = summarize(history(), null);
        replies.add("""
                {"message":{"content":"未结束"},"done":true,"done_reason":"length","prompt_eval_count":60,"eval_count":100}
                """);
        reply("回答。");
        ask(q);
        assertEquals("failed", usage().governance().history().action());
        assertEquals(265, usage().chat().totalTokens());
        reply("住宿上限 48 元。");
        reply("回答。");
        ask(q);
        assertEquals("failed", usage().governance().history().action());
        reply("这次摘要仍然很长。".repeat(80));
        reply("回答。");
        ask(q);
        assertEquals("discarded", usage().governance().history().action());
        replies.add("{\"error\":\"mock\"}");
        reply("回答。");
        ask(q);
        assertEquals(1, usage().chat().failed());
        assertEquals(1, usage().chat().incomplete());
        assertFalse(events.containsKey("memo"));
        for (int i = 1; i < requests.size(); i += 2) assertTrue(requests.get(i).toString().contains(OLD));
        assertEquals(List.of("回答。", "回答。", "回答。", "回答。"), events.get("token"));
    }

    @Test
    void disabledBelowThresholdAndTooLittleOldContentDoNotTriggerAnExtraCall() throws Exception {
        var off = new ContextPlan.Options(true, true, false, 256, false, false);
        reply("回答。");
        ask(new Assistant.Question(QUERY, "auto", history(), null, null, null, off, null));
        assertEquals("disabled", usage().governance().history().action());
        reply("回答。");
        ask(new Assistant.Question(QUERY, "auto", history()));
        assertEquals("unchanged", usage().governance().history().action());
        var raw = history();
        Collections.swap(raw, 1, 9);
        reply("回答。");
        ask(summarize(raw, null));
        assertEquals("unchanged", usage().governance().history().action());
        assertEquals(0, meter.snapshot().summaries().calls());
        assertEquals(3, requests.size());
    }

    @Test
    void overlongEarlierResponseFallsBackToSummarizingUserMessages() throws Exception {
        var raw = history();
        raw.set(1, new Assistant.Message("assistant", "建议".repeat(3600)));
        reply("去开会。");
        reply("收到。");
        ask(summarize(raw, null));
        assertEquals("created", usage().governance().history().action());
        assertFalse(usage().governance().warnings().isEmpty());
        assertFalse(requests.getFirst().at("/messages/1/content").asText().contains("建议"));
        assertTrue(memo().text().contains("不得乘飞机。"));
    }

    @Test
    void scopedKnowledgeNeverProcessesOldHistoryGuideOrMemo() throws Exception {
        var doc = kb.add("政策.md", "广州住宿上限为 530 元。".getBytes(UTF_8));
        var opts = new ContextPlan.Options(true, true, true, 256, true, true);
        var prior = new HistoryReducer.Memo(6, "失效的旧版规定", "0".repeat(64));
        reply("530 元。");
        ask(new Assistant.Question("广州住宿", "knowledge", history(), doc.id(), "bm25", false, opts, prior));
        assertEquals(1, requests.size());
        assertFalse(requests.getFirst().has("tools"));
        assertEquals("none", usage().governance().history().action());
        assertEquals("none", usage().governance().skill().action());
        assertFalse(requests.getFirst().toString().contains("旧版规定"));
        assertFalse(requests.getFirst().toString().contains("不得乘飞机"));
    }

    @Test
    void missingOrInterruptedFramesNeverPretendToBeMeasuredZero() throws Exception {
        replies.add("""
                {"message":{"content":"ok"},"done":true,"prompt_eval_count":4,"prompt_eval_cached_count":6,"eval_count":-5}
                """);
        ask("auto", "你好");
        assertEquals(1, usage().chat().incomplete());
        assertEquals(0, usage().chat().cacheReports());
        assertNull(usage().calls().getFirst().outputTokens());
        replies.add("""
                {"message":{"content":"partial"},"done":false}
                """);
        assertThrows(IOException.class, () -> ask("auto", "你好"));
        assertEquals(1, usage().chat().failed());
        assertEquals(1, usage().chat().incomplete());
        assertEquals(2, meter.snapshot().chat().calls());
        assertEquals(4, meter.snapshot().chat().inputTokens());
    }

    @Test
    void rejectsUnknownTool() throws IOException {
        call("book_hotel", "{}");
        ask("auto", "帮我订酒店");
        assertEquals(1, requests.size());
        assertTrue(events.containsKey("error"));
        assertFalse(events.containsKey("budget"));
        assertFalse(events.containsKey("token"));
    }

    @Test
    void reasoningLoopExposesOnlyNewToolsAndFeedsTheirObservationsToTheNextStep() throws Exception {
        var q=new Assistant.Question("帮我核对出差交通方案","auto",List.of());
        var plan=assistant.plan(q);
        var observed=new ArrayList<String>();
        plan.specialists.put("office_relations",new Assistant.Specialist("站点",value->{
            observed.add(value);return "办公点到杭州东站21分钟";
        }));
        plan.specialists.put("travel_offers",new Assistant.Specialist("车次",value->{
            observed.add(value);return "示例车票235元";
        }));
        call("office_relations","{\"query\":\"杭州办公点\"}");
        call("travel_offers","{\"query\":\"杭州东站\"}");
        reply("到东站约21分钟，示例车票235元。");
        assistant.respond(q,(type,data)->events.computeIfAbsent(type,k->new ArrayList<>()).add(data),plan);
        assertEquals(List.of("杭州办公点","杭州东站"),observed);
        assertEquals(3,requests.size());
        assertTrue(requests.getFirst().get("tools").toString().contains("office_relations"));
        assertFalse(requests.get(1).get("tools").toString().contains("office_relations"));
        assertFalse(requests.getLast().get("tools").toString().contains("travel_offers"));
        assertTrue(requests.getLast().get("messages").toString().contains("示例车票235元"));
        assertTrue(requests.getLast().get("messages").toString().contains("杭州东站21分钟"));
        assertFalse(events.containsKey("error"));
        assertEquals(List.of("chat","followup","followup"),plan.calls.stream().map(TokenUsage.Call::stage).toList());
    }

    @Test
    void twoToolCallsInOneFrameProduceTwoIndependentObservations() throws Exception {
        var q=new Assistant.Question("核对本月消费情况","auto",List.of());
        var plan=assistant.plan(q);
        plan.specialists.put("order_summary",new Assistant.Specialist("订单",value->"本月订单695元"));
        plan.specialists.put("travel_offers",new Assistant.Specialist("酒店",value->"示例价368元"));
        replies.add("""
                {"message":{"tool_calls":[{"function":{"name":"order_summary","arguments":{"query":"本月订单"}}},{"function":{"name":"travel_offers","arguments":{"query":"杭州酒店"}}}]},"done":true}
                """);
        reply("已查到两类资料。");
        assistant.respond(q,(type,data)->events.computeIfAbsent(type,k->new ArrayList<>()).add(data),plan);
        var messages=requests.getLast().get("messages");
        assertEquals(2,requests.size());
        assertEquals("本月订单695元",messages.get(messages.size()-2).get("content").asText());
        assertEquals("示例价368元",messages.get(messages.size()-1).get("content").asText());
        assertFalse(events.containsKey("error"));
    }

    @Test void planFiltersUnsupportedTravelClaimsAcrossSseFragmentsButKeepsActualDataAndBuffers() throws Exception {
        var text=new StringBuilder();
        var stream=new ItineraryStream("建议预留多久安检？",List.of("办公点至东站示例车程21 分钟"),text::append);
        stream.accept("上午出发。建议乘坐高铁约 4 小");
        assertEquals("上午出发。",text.toString());
        stream.accept("时直达；可以选G12");
        stream.accept("34次。车程21分钟。请提前30分钟到高铁站安检。第二天返程");
        var answer=stream.finish();
        assertEquals(answer,text.toString());
        assertTrue(answer.contains("建议优先考虑高铁"));
        assertFalse(answer.contains("G1234") || answer.contains("4 小"));
        assertTrue(answer.contains("请以实际查询为准") && answer.contains("21分钟") && answer.contains("30分钟"));
        assertTrue(answer.endsWith("第二天返程"));
    }
}
