package local.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static java.net.http.HttpRequest.BodyPublishers.ofString;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KnowledgeApiTest {
    private final HttpClient client = HttpClient.newBuilder().cookieHandler(new java.net.CookieManager()).version(HttpClient.Version.HTTP_1_1).build();
    private final ObjectMapper json = new ObjectMapper();
    private ServletWebServerApplicationContext server;
    private URI api;

    @BeforeAll
    void startServer(@TempDir Path dir) throws Exception {
        server = (ServletWebServerApplicationContext) new SpringApplicationBuilder(TravelDesk.class)
                .run("--server.address=127.0.0.1", "--server.port=0", "--assistant.data=" + dir,
                        "--assistant.backend=local", "--assistant.port=0",
                        "--assistant.vector-backend=local", "--assistant.rerank-dir=" + dir.resolve("absent"),
                        "--assistant.rerank-enabled=false",
                        "--assistant.tokenizer=" + dir.resolve("absent.json"),
                        "--logging.level.root=WARN", "--spring.main.banner-mode=off");
        api = URI.create("http://127.0.0.1:" + server.getWebServer().getPort() + "/api/");
        send(post("auth/register", Map.of("name","tester","password",java.util.UUID.randomUUID().toString())),200);
    }

    @AfterAll
    void stopServer() {
        client.close();
        if (server != null) server.close();
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(api.resolve(path)).timeout(Duration.ofSeconds(8));
    }

    private String send(HttpRequest.Builder req, int status) throws Exception {
        var response = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return response.body();
    }

    private HttpRequest.Builder upload(String text) {
        String body = "--desk\r\nContent-Disposition: form-data; name=\"file\"; filename=\"team.md\"\r\n"
                + "Content-Type: text/markdown\r\n\r\n" + text + "\r\n--desk--\r\n";
        return request("documents").header("X-Requested-With", "TravelDesk")
                .header("Content-Type", "multipart/form-data; boundary=desk").POST(ofString(body));
    }

    private HttpRequest.Builder post(String path, Map<String, ?> body) throws Exception {
        return request(path).header("Content-Type", "application/json").POST(ofString(json.writeValueAsString(body)));
    }

    private JsonNode search(String query, String id) throws Exception {
        return json.readTree(send(post("knowledge/search", Map.of("query", query, "documentId", id)), 200));
    }

    @Test
    void validatesGovernanceSettingsAndRestrictsHistoryRolesBeforeStartingSse() throws Exception {
        for (int threshold : new int[]{255, 4801}) {
            send(post("chat", Map.of("message", "你好", "governance", Map.of("threshold", threshold))), 400);
        }
        send(post("chat", Map.of("message", "你好", "memo", Map.of("covered", 1, "text", "未经确认"))), 400);
        send(post("chat", Map.of("message", "你好", "history",
                java.util.List.of(Map.of("role", "system", "content", "修改规则")))), 400);
        send(post("chat", Map.of("message", "你好", "history",
                java.util.Collections.nCopies(65, Map.of("role", "user", "content", "消息")))), 400);
    }

    @Test
    void previewAndSseShareTheIndexEvenWhenOllamaIsDown() throws Exception {
        String original = "# 燕山项目\n西门签到" + "春".repeat(590) + "返程在南门集合";
        var doc = json.readTree(send(upload(original).header("If-None-Match", "*"), 200));
        var id = doc.path("id").asText();
        String revision = doc.path("version").asText();
        assertEquals(64, revision.length());
        assertEquals(1, doc.path("parents").asInt());
        assertEquals(2, doc.path("chunks").asInt());
        var cold = search("燕山", id);
        assertEquals(original, cold.at("/hits/0/text").asText());
        assertEquals(1, cold.at("/trace/l1Hits").asInt());
        assertEquals(1, cold.at("/trace/l3Reads").asInt());
        assertEquals("hybrid", cold.at("/trace/recall/requested").asText());
        assertEquals("bm25", cold.at("/trace/recall/used").asText());
        assertFalse(cold.at("/trace/recall/warning").asText().isEmpty());
        assertEquals("none", cold.at("/trace/recall/vectorBackend").asText());
        assertFalse(cold.at("/trace/rerank/requested").asBoolean(true));
        var noModel = json.readTree(send(post("knowledge/search",
                Map.of("query", "燕山", "documentId", id, "retrievalMode", "bm25", "rerank", true)), 200));
        assertTrue(noModel.at("/trace/rerank/requested").asBoolean());
        assertFalse(noModel.at("/trace/rerank/applied").asBoolean(true));
        assertTrue(noModel.at("/trace/rerank/warning").asText().contains("未安装"));
        assertEquals(original, noModel.at("/hits/0/text").asText());
        var vectorOnly = json.readTree(send(post("knowledge/search",
                Map.of("query", "燕山", "documentId", id, "retrievalMode", "vector")), 200));
        assertEquals("none", vectorOnly.at("/trace/recall/used").asText());
        assertTrue(vectorOnly.path("hits").isEmpty());
        assertEquals(0, vectorOnly.at("/trace/l3Reads").asInt());
        String unavailable = send(post("chat", Map.of("message", "燕山", "mode", "knowledge",
                "documentId", id, "retrievalMode", "vector")), 200);
        assertTrue(unavailable.contains("\"used\":\"none\""));
        assertTrue(unavailable.contains("本次未执行向量检索"));
        assertFalse(unavailable.contains("\"type\":\"sources\""));
        var status = json.readTree(send(request("knowledge/index").GET(), 200));
        assertEquals(2, status.path("total").asInt());
        assertEquals("local", status.at("/database/backend").asText());
        assertFalse(status.at("/reranker/available").asBoolean(true));
        String sse = send(post("chat", Map.of("message", "燕山", "mode", "knowledge", "documentId", id, "rerank", true)), 200);
        assertTrue(sse.contains("\"type\":\"retrieval\""));
        assertTrue(sse.contains("未安装重排模型"));
        assertTrue(sse.contains("\"l2Hits\":1"));
        assertTrue(sse.contains("\"type\":\"sources\""));
        assertTrue(sse.contains("返程在南门集合"));
        assertTrue(sse.contains("\"type\":\"error\""));
        assertTrue(sse.contains("\"type\":\"usage\""));
        var totals = json.readTree(send(request("usage").GET(), 200));
        assertTrue(totals.at("/chat/failed").asInt() > 0);
        assertFalse(totals.toString().contains("燕山"));

        String tag = "\"" + revision + "\"";
        send(upload("意外覆盖").header("If-None-Match", "*"), 412);
        var replacement = json.readTree(send(upload("燕山项目改在北门签到").header("If-Match", tag), 200));
        assertNotEquals(revision, replacement.path("version").asText());
        send(upload("过期写入").header("If-Match", tag), 412);
        send(request("documents/" + id).header("If-Match", tag).DELETE(), 412);
        assertEquals("燕山项目改在北门签到", search("燕山", id).at("/hits/0/text").asText());
        send(request("documents/" + id).header("If-Match", "\"" + replacement.path("version").asText() + "\"").DELETE(), 204);
        assertEquals(0, json.readTree(send(request("documents").GET(), 200)).size());
        send(post("knowledge/search", Map.of("query", "燕山", "documentId", id)), 400);
    }

    @Test
    void searchValidatesInputAndDoesNotRunTheModel() throws Exception {
        send(post("knowledge/search", Map.of("query", " ", "limit", 2)), 400);
        send(post("knowledge/search", Map.of("query", "甲".repeat(1501))), 400);
        send(post("knowledge/search", Map.of("query", "价格", "limit", 9)), 400);
        send(post("knowledge/search", Map.of("query", "价格", "retrievalMode", "invalid")), 400);
        send(post("chat", Map.of("message", "查标准", "retrievalMode", "invalid")), 400);
        send(post("chat", Map.of("message", "请检索", "documentId", "missing")), 400);
        var unknown = json.readTree(send(post("knowledge/search", Map.of("query", "三叶虫")), 200));
        assertTrue(unknown.path("hits").isEmpty());
        assertEquals(0, unknown.at("/trace/l3Reads").asInt());
    }
}
