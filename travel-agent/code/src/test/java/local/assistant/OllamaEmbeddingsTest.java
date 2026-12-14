package local.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class OllamaEmbeddingsTest {
    private final ObjectMapper json = new ObjectMapper();
    private final List<JsonNode> posted = new CopyOnWriteArrayList<>();
    private final String modelName = "qwen3-embedding:0.6b";
    private HttpServer server;
    private OllamaEmbeddings model;
    private final TokenUsage usage = new TokenUsage();
    private volatile String tags = """
            {"models":[{"name":"qwen3-embedding:0.6b","digest":"v1"}]}""";
    private volatile String forced;

    private void reply(HttpExchange exchange, String value) throws IOException {
        try (exchange) {
            byte[] bytes = value.getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/tags", e -> reply(e, tags));
        server.createContext("/api/embed", e -> {
            var body = json.readTree(e.getRequestBody());
            posted.add(body);
            if (forced != null) {
                reply(e, forced);
                return;
            }
            String values = body.path("input").size() == 2 ? "[[4,0],[0,2]]" : "[[6,0]]";
            reply(e, "{\"prompt_eval_count\":12,\"embeddings\":" + values + "}");
        });
        server.start();
        model = new OllamaEmbeddings(json, server.getAddress().getPort(), modelName, usage);
    }

    @AfterEach
    void close() { server.stop(0); }

    @Test
    void sendsBatchedChildrenThenOneInstructionPrefixedQuery(@TempDir Path dir) throws Exception {
        try (var kb = new KnowledgeBase(new FileSegments(dir), new ParentCache.Local(), model, .4)) {
            kb.add("说明.md", "# 第一节\n高铁二等座\n## 第二节\n酒店".getBytes(UTF_8));
            var found = kb.retrieve("坐动车怎么选座？", 3, null, "hybrid");
            assertEquals("hybrid", found.trace().recall().used());
            assertEquals(1, found.hits().size());
            assertTrue(found.hits().getFirst().text().contains("高铁"));
            assertEquals(2, found.trace().recall().dimensions());
            assertEquals(2, posted.size());
            assertEquals(12, usage.snapshot().indexing().totalTokens());
            assertEquals(12, usage.snapshot().embeddings().totalTokens());
            assertEquals(0, usage.snapshot().chat().calls());
            assertEquals(1, found.trace().embeddingUsage().size());
            assertEquals(12L, found.trace().embeddingUsage().getFirst().inputTokens());
            assertEquals(modelName, posted.getFirst().get("model").asText());
            assertTrue(posted.getFirst().get("truncate").isBoolean());
            assertFalse(posted.getFirst().get("truncate").asBoolean());
            assertEquals(List.of("# 第一节\n高铁二等座", "# 第一节\n## 第二节\n酒店"),
                    json.convertValue(posted.getFirst().get("input"), List.class));
            String prompt = posted.getLast().at("/input/0").asText();
            assertTrue(prompt.startsWith("Instruct: "));
            assertTrue(prompt.endsWith("\nQuery: 坐动车怎么选座？"));
            kb.retrieve("高铁", 1, null, "bm25");
            assertEquals(2, posted.size());
            kb.retrieve("其他问法", 1, null, "vector");
            assertEquals(3, posted.size());
        }
    }

    @Test
    void refusesMissingRemoteAndUnversionedModels() throws Exception {
        for (Map<String,String> invalid : List.of(Map.of("name", "other", "digest", "ok"),
                Map.of("name", modelName, "digest", "cloud", "remote_model", "external"),
                Map.of("name", modelName))) {
            tags = json.writeValueAsString(Map.of("models", List.of(invalid)));
            assertThrows(EmbeddingModel.Unavailable.class, model::digest);
        }
        assertTrue(posted.isEmpty());
    }

    @Test
    void recordsReportedInputEvenWhenTheReturnedVectorIsInvalid() {
        forced = "{\"prompt_eval_count\":22,\"embeddings\":[[]]}";
        var captured = new java.util.ArrayList<TokenUsage.Call>();
        assertThrows(EmbeddingModel.Unavailable.class, () -> model.embedQuery(List.of("example"), captured::add));
        assertEquals(22, usage.snapshot().embeddings().inputTokens());
        assertEquals(1, usage.snapshot().embeddings().failed());
        assertEquals(0, usage.snapshot().embeddings().incomplete());
        assertFalse(captured.getFirst().completed());
        assertEquals(0, usage.snapshot().indexing().calls());
    }

    @Test
    void rejectsEmptyWrongShapeNonNumericAndPartialResponses() {
        for (String body : List.of("{}", "{\"error\":\"offline\"}", "{\"embeddings\":[[0],[1]]}",
                "{\"embeddings\":[[]]}", "{\"embeddings\":[[null,0]]}", "{\"embeddings\":[[\"0.7\",0.1]]}")) {
            forced = body;
            assertThrows(EmbeddingModel.Unavailable.class, () -> model.embed(List.of("test")));
        }
    }
}
