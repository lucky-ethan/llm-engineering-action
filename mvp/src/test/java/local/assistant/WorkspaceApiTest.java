package local.assistant;

import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceApiTest {
    private final ObjectMapper json=new ObjectMapper();
    private ServletWebServerApplicationContext server;
    private URI base;
    @TempDir Path data;

    private void start() {
        server = (ServletWebServerApplicationContext) new SpringApplicationBuilder(TravelDesk.class)
                .run("--server.address=127.0.0.1","--server.port=0","--assistant.data="+data,
                        "--assistant.backend=local","--assistant.port=0","--assistant.vector-backend=local",
                        "--assistant.tokenizer="+data.resolve("absent"),"--assistant.rerank-enabled=false",
                        "--assistant.graph=off","--assistant.mcp=off",
                        "--logging.level.root=WARN","--spring.main.banner-mode=off");
        base=URI.create("http://127.0.0.1:"+server.getWebServer().getPort()+"/api/");
    }
    @AfterEach void stop() { if (server!=null) server.close(); }

    private final class Client implements AutoCloseable {
        final HttpClient http=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .cookieHandler(new CookieManager()).build();
        String send(HttpRequest.Builder builder,int expected) throws Exception {
            var result=http.send(builder.timeout(Duration.ofSeconds(25)).build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(expected,result.statusCode(),result.body());
            return result.body();
        }
        HttpRequest.Builder path(String p) {return HttpRequest.newBuilder(base.resolve(p));}
        JsonNode call(String method,String p,Object body,int expected) throws Exception {
            var req=path(p).header("Content-Type","application/json");
            req.method(method,body==null?HttpRequest.BodyPublishers.noBody():
                    HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            String value=send(req,expected);
            return value.isBlank()?json.nullNode():json.readTree(value);
        }
        JsonNode get(String path) throws Exception {return call("GET",path,null,200);}
        JsonNode post(String path,Object body) throws Exception {return call("POST",path,body,200);}
        JsonNode register(String name) throws Exception {return post("auth/register",Map.of("name",name,"password","pass-for-test"));}
        JsonNode upload(String endpoint,String name,String body) throws Exception {
            var content="--form\r\nContent-Disposition: form-data; name=\"file\"; filename=\""+name+"\"\r\n"
                    +"Content-Type: text/plain\r\n\r\n"+body+"\r\n--form--\r\n";
            return json.readTree(send(path(endpoint).header("Content-Type","multipart/form-data; boundary=form")
                    .header("X-Requested-With","TravelDesk").header("If-None-Match","*")
                    .POST(HttpRequest.BodyPublishers.ofString(content)),endpoint.startsWith("imports")?202:200));
        }
        String chat(Map<String,?> body) throws Exception {
            return send(path("chat").header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))),200);
        }
        public void close(){http.close();}
    }

    @Test void privateSessionsMemoriesOrdersDocumentsAndDepartmentsStayIsolated() throws Exception {
        start();
        try(var a=new Client();var b=new Client()) {
            b.call("GET","sessions",null,401);
            var admin=a.register("admin");
            assertTrue(admin.path("admin").asBoolean());
            var user=b.register("other");
            assertFalse(user.path("admin").asBoolean());
            b.call("GET","admin/users",null,403);
            b.call("GET","insights?system=true",null,403);
            var aDoc=a.upload("documents","team.md","临沧项目集合点是茶园。");
            var bDoc=b.upload("documents","team.md","临沧项目集合点是西站。");
            assertNotEquals(aDoc.get("id"),bDoc.get("id"));
            assertEquals(1,b.get("documents").size());
            assertFalse(b.post("knowledge/search",Map.of("query","临沧项目")).toString().contains("茶园"));
            String privateId=aDoc.path("id").asText();
            b.call("POST","knowledge/search",Map.of("query","集合点","documentId",privateId),400);
            b.call("DELETE","documents/"+privateId,null,404);
            b.call("PUT","documents/"+privateId+"/visibility",Map.of("visibility","all"),404);
            for (var person:List.of(admin,user)) a.call("PUT","admin/users/"+person.path("id").asText()+"/department",
                    Map.of("department","研发"),200);
            a.call("PUT","documents/"+privateId+"/visibility",Map.of("visibility","department"),200);
            assertEquals(2,b.get("documents").size());
            var library=server.getBean(Library.class);
            var actor=new Account(user.get("id").asText(),"other","研发",false);
            var scope=library.scope(actor);
            var matched=server.getBean(KnowledgeBase.class).retrieve("临沧项目",2,privateId,"bm25",false,new ArrayList<>(),scope);
            assertFalse(matched.hits().isEmpty());
            library.verify(actor,scope,matched);
            assertTrue(b.post("knowledge/search",Map.of("query","临沧项目")).toString().contains("茶园"));
            a.call("PUT","admin/users/"+user.get("id").asText()+"/department",Map.of("department","运营"),200);
            assertEquals(1,b.get("documents").size());
            assertThrows(AccessFault.class,()->library.verify(actor,scope,matched));
            var fact=a.post("memories",Map.of("text","我喜欢靠窗座位"));
            assertEquals(0,b.get("memories").size());
            b.call("DELETE","memories/"+fact.get("id").asText(),null,404);
            var chat=a.post("sessions",Map.of());
            String key=chat.get("id").asText();
            b.call("GET","sessions/"+key,null,404);
            b.call("DELETE","sessions/"+key,null,404);
            assertTrue(b.chat(Map.of("message","你好","conversationId",key)).contains("未找到"));
            assertEquals(0,b.get("sessions").size());
            var trip=b.post("trips",Map.of("city","杭州","date","2026-12-12","kind","酒店","amount",326));
            var url="trips/"+trip.get("id").asText()+"/actions";
            b.call("POST",url,Map.of("action","approve"),403);
            a.call("POST",url,Map.of("action","cancel"),404);
            assertEquals("已批准",a.post(url,Map.of("action","approve")).get("status").asText());
            assertEquals("已预订",b.post(url,Map.of("action","book")).get("status").asText());
            b.call("POST",url,Map.of("action","book"),409);
            assertEquals("报销中",b.post(url,Map.of("action","reimburse")).get("status").asText());
            assertEquals("已报销",a.post(url,Map.of("action","settle")).get("status").asText());
            assertFalse(a.get("trips").toString().contains(trip.get("id").asText()));
            b.post("auth/logout",Map.of());
            b.call("GET","trips",null,401);
        }
    }

    @Test void durableTranscriptAndMeterSurviveRebootAndRejectStaleWriters() throws Exception {
        start();
        try (var a=new Client()) {
            a.register("alice");
            String key=a.post("sessions",Map.of()).path("id").asText();
            var body=Map.of("message","出差三天两晚，往返高铁 1100 元，酒店每晚 420 元，每日补贴 100 元，算预算",
                    "conversationId",key,"revision",0);
            assertTrue(a.chat(body).contains("2240.00"));
            assertTrue(a.chat(body).contains("已变更"));
            assertEquals("done",a.get("sessions/"+key).at("/turns/0/phase").asText());
            a.post("memories",Map.of("text","我不坐红眼航班"));
            assertTrue(a.chat(Map.of("message","你好，请讲个故事")).contains("模型连接中断"));
            var before=a.get("insights");
            assertTrue(before.at("/total/chat/failed").asInt()>0);
            stop();
            start();
            a.post("auth/login",Map.of("name","alice","password","pass-for-test"));
            assertEquals(1,a.get("sessions").size());
            assertTrue(a.get("sessions/"+key).at("/turns/0/answer").asText().contains("2240.00"));
            assertEquals(before.get("total"),a.get("insights").get("total"));
            assertTrue(a.get("memories").toString().contains("红眼"));
            a.call("DELETE","sessions/"+key,null,200);
            assertTrue(a.get("sessions").isEmpty());
        }
    }

    @Test void durableImportsReturnSearchableRowsAndRejectMalformedData() throws Exception {
        start();
        try (var client=new Client()) {
            client.register("team");
            var job=client.upload("imports","fees.csv","地区,餐补\n浙江,88\n广东,99");
            var bad=client.upload("imports","doc.pdf","not a pdf");
            long until=System.nanoTime()+Duration.ofSeconds(12).toNanos();
            while (System.nanoTime()<until) {
                job=client.get("imports/"+job.get("id").asText());
                bad=client.get("imports/"+bad.get("id").asText());
                if (job.get("phase").asText().equals("done") && bad.get("phase").asText().equals("failed")) break;
                Thread.sleep(100);
            }
            assertEquals("done",job.get("phase").asText(),job.toString());
            assertEquals("failed",bad.get("phase").asText());
            var query=client.post("knowledge/search",Map.of("query","浙江","retrievalMode","bm25"));
            assertTrue(query.at("/hits/0/text").asText().contains("餐补为88"));
            assertEquals("fees.csv",query.at("/hits/0/name").asText());
        }
    }

    @Test void budgetResumesWithoutRerunningCompletedStepsAndCanBeRestated() throws Exception {
        start();
        try (var a=new Client()) {
            a.register("alice");
            String key=a.post("sessions",Map.of()).get("id").asText();
            var response=a.chat(Map.of("message","查我的订单，再算出差三天两晚的预算","conversationId",key));
            assertTrue(response.contains("1675.00") && response.contains("请明确"),response);
            var pending=a.get("sessions/"+key).get("notebook");
            assertEquals("waiting",pending.path("state").asText());
            assertEquals(1,pending.path("cursor").asInt());
            var next=a.chat(Map.of("message","补充，出差三天两晚，往返1100元，酒店每晚420元，每日补贴100元","conversationId",key));
            assertTrue(next.contains("2240.00") && next.contains("resume"),next);
            assertFalse(next.contains("\"source\":\"sql\""));
            assertEquals("done",a.get("sessions/"+key).at("/notebook/state").asText());
            var waitForCity=a.chat(Map.of("message","请查票比价","conversationId",key));
            assertTrue(waitForCity.contains("目的地"),waitForCity);
            var unavailable=a.chat(Map.of("message","杭州","conversationId",key));
            assertTrue(unavailable.contains("resume") && unavailable.contains("比价服务暂不可用"),unavailable);
            assertEquals("failed",a.get("sessions/"+key).at("/notebook/state").asText());
            var fallback=a.chat(Map.of("message","杭州办公室附近有哪些协议酒店","conversationId",key));
            assertTrue(fallback.contains("图谱服务暂不可用") && fallback.contains("\"type\":\"retrieval\""),fallback);
        }
    }

    @Test void hooksLimitsAndCircuitProbeHaveAccountAndToolBoundaries() throws Exception {
        start();
        try (var a=new Client();var b=new Client()) {
            var owner=a.register("owner");
            b.register("member");
            var db=server.getBean(DeskStore.class);
            var time=new java.util.concurrent.atomic.AtomicLong(1000);
            var guard=new ToolGuard(db,time::get);
            var delayed=guard.acquire("mcp",true);
            for(int i=0;i<3;i++) guard.complete(guard.acquire("mcp",true),false);
            guard.complete(delayed,true);
            assertEquals("OPEN",guard.state("mcp").state());
            assertTrue(guard.available("sql"));
            assertThrows(ToolGuard.Open.class,()->guard.acquire("mcp",true));
            time.addAndGet(30_001);
            assertEquals("HALF_OPEN",guard.state("mcp").state());
            var probe=guard.acquire("mcp",true);
            assertThrows(ToolGuard.Open.class,()->guard.acquire("mcp",true));
            guard.complete(probe,true);
            assertEquals("CLOSED",guard.state("mcp").state());
            assertTrue(guard.available("mcp"));

            var round=server.getBean(HookBus.class).round();
            b.call("GET","ops",null,403);
            b.call("PUT","ops/hooks/FOLD",Map.of("enabled",false),403);
            a.call("PUT","ops/hooks/FOLD",Map.of("enabled",false),200);
            assertTrue(round.on(HookBus.Hook.FOLD));
            assertFalse(server.getBean(HookBus.class).round().configure(ContextPlan.Options.DEFAULT).foldSkills());
            assertEquals(8,a.get("ops").path("hooks").size());
            b.call("POST","ops/tools/mcp/reset",Map.of(),403);
            a.post("ops/tools/mcp/reset",Map.of());

            String key=a.post("sessions",Map.of()).get("id").asText();
            var actor=new Account(owner.path("id").asText(),"owner","",true);
            var ledger=server.getBean(Ledger.class);
            try(var bound=ledger.within(actor,key,"test");
                var counted=server.getBean(TokenUsage.class).new Sample("chat","test",null)) {
                counted.firstToken();
                counted.finish(json.readTree("{\"prompt_eval_count\":85,\"eval_count\":15,\"prompt_eval_cached_count\":30}"));
            }
            var stats=a.get("insights");
            assertEquals(100,stats.at("/total/chat/totalTokens").asLong());
            assertEquals(30,stats.at("/total/chat/cachedTokens").asLong());
            assertEquals(7,stats.get("trend").size());
            assertEquals(0,b.get("insights").at("/total/chat/calls").asInt());
            a.call("PUT","sessions/"+key,Map.of("budget",100),200);
            assertTrue(a.chat(Map.of("message","我的订单","conversationId",key)).contains("达到 Token 预算"));
            assertTrue(a.get("sessions/"+key).get("turns").isEmpty());
            a.call("PUT","sessions/"+key,Map.of("budget",0),200);
            assertTrue(a.chat(Map.of("message","我的订单","conversationId",key)).contains("1675.00"));
            a.call("DELETE","sessions/"+key,null,200);
            assertEquals(100,a.get("insights").at("/total/chat/totalTokens").asLong());
            assertTrue(a.get("insights").get("conversations").isEmpty());
        }
    }

    @Test void scopedQuestionsDoNotInheritDifferentDocumentOrPersonalOrders() throws Exception {
        start();
        try (var a=new Client()) {
            a.register("alice");
            String key=a.post("sessions",Map.of()).get("id").asText();
            String one=a.upload("documents","one.md","完全无关的内容").path("id").asText();
            String two=a.upload("documents","two.md","另一条内容").path("id").asText();
            a.chat(Map.of("message","我的上海订单","conversationId",key));
            var request=new HashMap<String,Object>(Map.of("mode","knowledge","message","那杭州呢",
                    "documentId",one,"retrievalMode","bm25","conversationId",key));
            assertFalse(a.chat(request).contains("订单"));
            request.put("message","上海酒店限价");
            a.chat(request);
            request.put("message","那杭州呢");
            assertTrue(a.chat(request).contains("杭州酒店限价"));
            request.put("message","那深圳呢");
            request.put("documentId",two);
            assertFalse(a.chat(request).contains("酒店限价"));
        }
    }

    @Test void repeatedTravelPreferencesAreOptOutScopedAndNeverOverwriteOrResurrect() throws Exception {
        start();
        try(var a=new Client();var b=new Client()) {
            a.register("alice");
            b.register("bob");
            String first=a.post("sessions",Map.of()).path("id").asText();
            String second=a.post("sessions",Map.of()).path("id").asText();
            for (int i=0;i<2;i++) a.chat(Map.of("message","我不坐红眼航班","conversationId",first));
            assertTrue(a.get("memories").isEmpty());
            a.chat(Map.of("message","我不坐红眼航班"));
            assertTrue(a.get("memories").isEmpty());
            assertTrue(a.chat(Map.of("message","我不坐红眼航班。","conversationId",second)).contains("已保存为长期偏好"));
            var entry=a.get("memories").get(0);
            assertEquals("我不坐红眼航班",entry.get("text").asText());
            assertTrue(b.get("memories").isEmpty());
            a.call("DELETE","memories/"+entry.get("id").asText(),null,200);
            a.chat(Map.of("message","我不坐红眼航班","conversationId",second));
            assertTrue(a.get("memories").isEmpty());
            a.call("PUT","memories/learning",Map.of("enabled",false),200);
            assertTrue(b.get("memories/learning").path("enabled").asBoolean());
            for (int i=0;i<3;i++) a.chat(Map.of("message","我常坐国航","conversationId",second));
            assertTrue(a.get("memories").isEmpty());
            a.call("PUT","memories/learning",Map.of("enabled",true),200);
            a.post("memories",Map.of("category","交通","text","优先动车"));
            for (int i=0;i<3;i++) a.chat(Map.of("message","我不坐红眼航班","conversationId",first));
            assertEquals("优先动车",a.get("memories").at("/0/text").asText());
            a.call("POST","chat",Map.of("message","记住我的密码是测试内容","conversationId",first),400);
            assertFalse(a.get("sessions/"+first).toString().contains("我的密码"));
        }
    }
}
