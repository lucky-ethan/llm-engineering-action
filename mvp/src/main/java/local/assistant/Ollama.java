package local.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;

/** Local Ollama chat and native tool calls. Only the public response, never model reasoning, is forwarded. */
final class Ollama {
    static final int WINDOW = 8192, REPLY = 768;
    interface Tokens { void accept(String text) throws IOException; }
    record Status(String model, boolean ready, String message) {}
    record Turn(String content, List<JsonNode> calls) {}

    private final ObjectMapper json;
    private final URI endpoint;
    private final String model;
    private final String helper;
    private final TokenUsage usage;

    Ollama(ObjectMapper json, int port, String model) {
        this(json, port, model, new TokenUsage());
    }

    Ollama(ObjectMapper json, int port, String model, TokenUsage usage) {
        this(json,port,model,usage,model);
    }

    Ollama(ObjectMapper json,int port,String model,TokenUsage usage,String helper) {
        this.helper=helper==null || helper.isBlank()?model:helper;
        this.json = json;
        this.endpoint = URI.create("http://127.0.0.1:" + port + "/api/");
        this.model = model;
        this.usage = usage;
    }

    private HttpURLConnection connect(String path, int timeout) throws IOException {
        var connection = (HttpURLConnection) endpoint.resolve(path).toURL().openConnection(Proxy.NO_PROXY);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(2000);
        connection.setReadTimeout(timeout);
        return connection;
    }

    Status status() {
        try (var input = connect("tags", 3000).getInputStream()) {
            for (var entry : json.readTree(input).path("models")) {
                String name = entry.path("name").asText();
                if (name.equals(model) || name.equals(model + ":latest")) {
                    return new Status(model, true, "本机模型可用");
                }
            }
            return new Status(model, false, "未找到模型 " + model + "，请在 Ollama 中安装或调整 OLLAMA_MODEL。");
        } catch (IOException e) {
            return new Status(model, false, "未连接到本机 Ollama。请启动 Ollama 后重试，或切换到知识库查看原文。");
        }
    }

    Turn chat(List<Object> messages, List<Object> tools, Tokens send, String stage,
              Consumer<TokenUsage.Call> capture) throws IOException {
        return invoke(messages,tools,send,stage,capture,null);
    }

    String classify(String instruction,String prompt,Object schema,Consumer<TokenUsage.Call> capture) throws IOException {
        var result = invoke(List.of(new Assistant.Message("system",instruction),new Assistant.Message("user",prompt)),
                List.of(), token->{}, "route", capture, schema);
        if (!result.calls.isEmpty()) throw new IOException("Unexpected tool calls");
        return result.content;
    }

    private Turn invoke(List<Object> messages, List<Object> tools, Tokens send, String stage,
                        Consumer<TokenUsage.Call> capture,Object schema) throws IOException {
        var body = new LinkedHashMap<String, Object>();
        boolean summary=stage.equals("summary") || stage.equals("route");
        String selected=summary?helper:model;
        body.put("model", selected);
        if (schema!=null) body.put("format",schema);
        body.put("messages", messages);
        body.put("think", false);
        body.put("stream", true);
        body.put("options", Map.of("temperature", summary ? 0.0 : 0.1, "num_ctx", WINDOW,
                "num_predict", summary ? 320 : REPLY));
        if (!tools.isEmpty()) body.put("tools", tools);
        var conn = connect("chat", summary ? 30000 : 90000);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        try (var sample = usage.new Sample(stage, selected, capture)) {
            try (var out = conn.getOutputStream()) {
                // A stable tool schema is also part of the model's rendered prefix.
                json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValue(out, body);
            }
            if (conn.getResponseCode() != 200) throw new IOException("Ollama HTTP " + conn.getResponseCode());
            var calls = new ArrayList<JsonNode>();
            var answer = new StringBuilder();
            try (var reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) continue;
                    var frame = json.readTree(line);
                    if (frame == null || frame.has("error")) throw new IOException("Ollama generation failed");
                    boolean done = frame.path("done").asBoolean();
                    if (done) sample.finish(frame);
                    var msg = frame.path("message");
                    msg.path("tool_calls").forEach(calls::add);
                    String piece = msg.path("content").asText("");
                    if (!piece.isEmpty()) {
                        sample.firstToken();
                        send.accept(piece);
                        answer.append(piece);
                    }
                    if (done) {
                        if ("length".equals(frame.path("done_reason").asText())) {
                            if (summary) throw new IOException("Incomplete summary");
                            send.accept("\n（已到本次回复长度上限）");
                        }
                        return new Turn(answer.toString(), calls);
                    }
                }
            }
            throw new EOFException("Incomplete Ollama response");
        } finally {
            conn.disconnect();
        }
    }
}
