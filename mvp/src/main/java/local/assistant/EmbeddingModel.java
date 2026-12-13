package local.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** Document input and query input use the same local model. Never send them to the chat endpoint. */
interface EmbeddingModel {
    String name();
    String digest() throws IOException;
    float[][] embed(List<String> texts) throws IOException;

    default float[][] embedQuery(List<String> texts, Consumer<TokenUsage.Call> capture) throws IOException {
        return embed(texts);
    }

    default String query(String text) {
        if (!name().toLowerCase(Locale.ROOT).contains("qwen3-embedding")) return text;
        return "Instruct: 根据问题，检索能直接回答该问题的原文片段。\nQuery: " + text;
    }

    final class Unavailable extends IOException {
        Unavailable(String reason) { super(reason); }
    }
}

final class OllamaEmbeddings implements EmbeddingModel {
    private final ObjectMapper json;
    private final URI endpoint;
    private final String model;
    private final TokenUsage usage;

    OllamaEmbeddings(ObjectMapper json, int port, String model) {
        this(json, port, model, new TokenUsage());
    }

    OllamaEmbeddings(ObjectMapper json, int port, String model, TokenUsage usage) {
        this.usage = usage;
        this.json = json;
        this.endpoint = URI.create("http://127.0.0.1:" + port + "/api/");
        this.model = model.strip();
        if (this.model.isEmpty() || this.model.toLowerCase(Locale.ROOT).contains("cloud")) {
            throw new IllegalArgumentException("请使用本机已安装的向量模型。");
        }
    }

    public String name() { return model; }

    private HttpURLConnection connect(String path, int timeout) throws IOException {
        var conn = (HttpURLConnection) endpoint.resolve(path).toURL().openConnection(Proxy.NO_PROXY);
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(1200);
        conn.setReadTimeout(timeout);
        return conn;
    }

    // A tag may be repointed to new weights with the same dimension. Keep their indexes separate.
    public String digest() throws IOException {
        var conn = connect("tags", 2000);
        try (var in = conn.getInputStream()) {
            var tags = json.readTree(in);
            if (tags != null) for (var tag : tags.path("models")) {
                String name = tag.path("name").asText();
                if (name.equals(model) || name.equals(model + ":latest")) {
                    if (!tag.path("remote_model").asText("").isBlank() || !tag.path("remote_host").asText("").isBlank()) {
                        throw new Unavailable("仅支持本地向量模型。");
                    }
                    String digest = tag.path("digest").asText("");
                    if (digest.isBlank()) throw new Unavailable("无法识别向量模型版本。");
                    return digest;
                }
            }
            throw new Unavailable("Ollama 未安装向量模型 " + model + "。");
        } finally {
            conn.disconnect();
        }
    }

    public float[][] embed(List<String> texts) throws IOException {
        return embedQuery(texts, null);
    }

    public float[][] embedQuery(List<String> texts, Consumer<TokenUsage.Call> capture) throws IOException {
        var conn = connect("embed", 25000);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        try (var sample = usage.new Sample(capture == null ? "index" : "embedding", model, capture)) {
            try (var out = conn.getOutputStream()) {
                json.writeValue(out, Map.of("model", model, "input", texts, "truncate", false));
            }
            if (conn.getResponseCode() != 200) {
                throw new Unavailable("本机向量计算失败，请检查模型和输入长度。");
            }
            try (var in = conn.getInputStream()) {
                var root = json.readTree(in);
                sample.observe(root);
                if (root == null || !root.path("embeddings").isArray() || root.has("error")
                        || root.path("embeddings").size() != texts.size()) {
                    throw new Unavailable("向量模型返回的数量与输入不一致。");
                }
                float[][] vectors = new float[texts.size()][];
                int i = 0;
                for (var row : root.path("embeddings")) {
                    if (!row.isArray() || row.isEmpty() || row.size() > VectorIndex.MAX_DIMENSIONS) {
                        throw new Unavailable("向量维度无效。");
                    }
                    float[] vector = new float[row.size()];
                    int j = 0;
                    for (var value : row) {
                        if (!value.isNumber()) throw new Unavailable("向量中包含非数值。");
                        vector[j++] = value.floatValue();
                    }
                    vectors[i++] = vector;
                }
                sample.finish(root);
                return vectors;
            }
        } finally {
            conn.disconnect();
        }
    }
}
