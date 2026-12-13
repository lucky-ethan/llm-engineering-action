package local.assistant;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static local.assistant.IntentRouter.Task.*;
import static org.junit.jupiter.api.Assertions.*;

class IntentRouterTest {
    private final ObjectMapper mapper=new ObjectMapper();
    private ContextPlan plan() {
        return new ContextPlan(ContextPlan.Options.DEFAULT,new PromptSizer(),2400);
    }
    private Assistant.Question ask(String question) { return new Assistant.Question(question,"auto",List.of()); }

    @Test void followupsUseRecentRelevantUserQueryAndNeverAssistantWords() {
        var history=List.of(new Assistant.Message("user","上海酒店住宿标准是什么？"),
                new Assistant.Message("assistant","北京限价怎么定？"),
                new Assistant.Message("user","那杭州呢？"),new Assistant.Message("assistant","示例"));
        assertEquals("深圳酒店住宿标准是什么？",IntentRouter.rewrite("那深圳呢",history));
        assertEquals("上海酒店住宿上限",IntentRouter.rewrite("请问，魔都旅馆限价",List.of()));
        assertTrue(IntentRouter.rules("按照我的偏好规划杭州行程").contains(PLAN));
        assertFalse(IntentRouter.rules("按照我的偏好规划杭州行程").contains(MEMORY));
        assertEquals(Set.of(MEMORY),IntentRouter.rules("我有哪些已保存的偏好？"));
        assertTrue(Preferences.instruction("记住了什么？").isEmpty());
        String request="记住我喜欢靠窗，同时查我的订单";
        assertEquals(Set.of(MEMORY,SQL),IntentRouter.rules(request));
        assertEquals("我喜欢靠窗",Preferences.instruction(request).orElseThrow());
        assertTrue(Preferences.habit("我不坐红眼航班？").isEmpty());
        assertTrue(Preferences.habit("他说我喜欢坐高铁").isEmpty());
        assertEquals(Set.of(MEMORY),IntentRouter.rules("我不坐红眼航班。"));
        assertEquals("我喜欢靠窗",Preferences.instruction("请帮我记住我喜欢靠窗").orElseThrow());
    }

    @Test void compoundQueriesKeepPrivatePredicatesSeparate() {
        String q="请查本月订单，再查杭州办公室附近的协议酒店";
        assertEquals(Set.of(SQL,GRAPH),IntentRouter.rules(q));
        assertEquals("请查本月订单",MasterAgent.clause(q,SQL));
        assertFalse(MasterAgent.clause(q,GRAPH).contains("本月"));
        String compound="上海酒店住宿标准是什么，同时查询我的出差订单";
        assertFalse(MasterAgent.clause(compound,SQL).contains("上海"));
        assertTrue(MasterAgent.clause(compound,POLICY).contains("上海酒店"));
        String three="查本月订单，同时查上海酒店住宿上限和杭州办公室的协议酒店。";
        assertEquals("查上海酒店住宿上限",MasterAgent.clause(three,POLICY));
        assertEquals("杭州办公室的协议酒店",MasterAgent.clause(three,GRAPH));
        assertEquals("查本月订单",MasterAgent.clause(three,SQL));
        assertEquals("上海酒店价格和高铁票价",MasterAgent.clause("上海酒店价格和高铁票价",OFFERS));
        assertEquals("杭州办公室的协议酒店和附近的车站",MasterAgent.clause("杭州办公室的协议酒店和附近的车站",GRAPH));
        assertFalse(OfficeGraph.hasScope("办公室附近的酒店"));
        assertTrue(OfficeGraph.hasScope("查询全部城市"));
        var hotel=OfficeGraph.compile("上海办公室附近最近的协议酒店");
        assertEquals("上海",hotel.params().get("city"));
        assertTrue(hotel.statement().contains("PARTNER") && hotel.statement().contains("$city"));
        assertTrue(hotel.statement().endsWith("LIMIT 1"));
        assertFalse(hotel.statement().contains("上海"));
        var transport=OfficeGraph.compile("从钱江办公点到杭州东站怎么走");
        assertEquals("杭州东站",transport.params().get("destination"));
        assertTrue(transport.statement().contains("CONNECTED"));
    }

    @Test void l2UsesDifferentIntentMarginAndReusesExampleBank() {
        var embed=new EmbeddingModel() {
            int batches;
            public String name(){return "fake";}
            public String digest(){return "v1";}
            public float[][] embed(List<String> input) {
                if (input.size()>1) batches++;
                return input.stream().map(q->q.contains("给报多少") || q.contains("食宿开销")
                        ?new float[]{1,0}:new float[]{0,1}).toArray(float[][]::new);
            }
        };
        var router=new IntentRouter(null,embed,mapper,.73);
        for (int i=0;i<2;i++) {
            var route=router.route(ask("食宿开销可以拿回多少"),plan(),true);
            assertEquals("L2",route.layer());
            assertEquals(List.of(POLICY),route.tasks());
            assertEquals(1,route.confidence());
        }
        assertEquals(1,embed.batches);
        assertEquals("L1",router.route(ask("查询我的订单"),plan(),true).layer());
        var forced=new Assistant.Question("那杭州呢","knowledge",List.of(new Assistant.Message("user","上海订单")));
        var decision=router.route(forced,plan(),true);
        assertEquals("manual",decision.layer());
        assertEquals("那杭州呢",decision.query());
    }

    @Test void l0AndL3UseSchemaConfineWorkflowAndFallBackOnMalformedOutput() throws Exception {
        var received=new AtomicReference<JsonNode>();
        var reply=new AtomicReference<>("{“tasks”：[“POLICY”，“MEMORY”，“BOOK”]，“query”：“成都住宿标准”，}");
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/chat",exchange->{
            received.set(mapper.readTree(exchange.getRequestBody()));
            var data=mapper.writeValueAsBytes(Map.of("message",Map.of("content",reply.get()),"done",true,
                    "prompt_eval_count",35,"eval_count",12));
            exchange.sendResponseHeaders(200,data.length);
            try (var out=exchange.getResponseBody()) {out.write(data);}
        });
        server.start();
        try {
            var model=new Ollama(mapper,server.getAddress().getPort(),"main",new TokenUsage(),"small");
            var router=new IntentRouter(model,null,mapper,.75);
            var context=plan();
            var route=router.route(ask("成都过夜能拿回多少"),context,false);
            assertEquals("L3",route.layer());
            assertEquals("成都住宿标准",route.rewrite());
            assertEquals(List.of(POLICY),route.tasks());
            assertEquals("small",received.get().path("model").asText());
            assertTrue(received.get().at("/format/properties/tasks/items/enum").isArray());
            assertEquals("route",context.calls.getFirst().stage());
            assertEquals(35L,context.calls.getFirst().inputTokens());
            reply.set("{\"tasks\":[\"POLICY\"],\"query\":\"上海住宿上限900元\"}");
            assertEquals("",router.route(ask("成都过夜能拿回多少"),plan(),false).rewrite());
            reply.set("unusable");
            route=router.route(ask("查我的订单，再查杭州办公室附近的协议酒店"),plan(),false);
            assertEquals("L0 → L3",route.layer());
            assertEquals(List.of(SQL,GRAPH),route.tasks());
            assertFalse(route.fallback().isEmpty());
            assertEquals(List.of(CHAT),router.route(ask("随便说几个字"),plan(),false).tasks());
        } finally {server.stop(0);}
    }

    @Test void tolerantParserHandlesWrappedJsonAndRejectsAmbiguousObjects() throws Exception {
        var parser=new StructuredOutput(mapper);
        var encoded=mapper.writeValueAsString("{\"tasks\":[\"SQL\"]}");
        assertEquals("SQL",parser.object(encoded).orElseThrow().at("/tasks/0").asText());
        assertEquals("A，B",parser.object("结果 {query: “A，B”， tasks:['SQL',],}").orElseThrow().get("query").asText());
        assertTrue(parser.object("{\"tasks\":1,\"tasks\":2}").isEmpty());
        assertTrue(parser.object("bad".repeat(5000)).isEmpty());
    }
}
