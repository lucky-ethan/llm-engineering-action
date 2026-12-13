package local.assistant;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** P2. Construct a disposable model view; never change the sources displayed to the user. */
final class ToolResults {
    private final ObjectMapper json;

    ToolResults(ObjectMapper json) { this.json = json; }

    String evidence(List<KnowledgeBase.Hit> hits, ContextPlan plan) throws IOException {
        // Whitelist business fields. Internal ids, offsets, scores and cache traces stay out of the prompt.
        ArrayNode original = json.createArrayNode();
        for (var hit : hits) {
            int sequence = original.size() + 1;
            original.addObject().put("序号", sequence).put("文件", hit.name()).put("原文", hit.text());
        }
        String raw = json.writeValueAsString(original);
        int before = plan.sizes.count(raw);
        if (Boolean.FALSE.equals(plan.options.compactTools())) {
            plan.toolSize("disabled", before, before);
            return raw;
        }

        var view = compact(original);
        Map<String, Integer> files = new HashMap<>(), texts = new HashMap<>();
        for (var item : view) {
            var row = (ObjectNode) item;
            // Preserve all citation numbers, even if two sources contain exactly the same text.
            reference(row, "文件", files);
            reference(row, "原文", texts);
        }
        String result = json.writeValueAsString(view);
        int after = plan.sizes.count(result);
        if (after >= before) {
            plan.toolSize("unchanged", before, before);
            return raw;
        }
        plan.toolSize("compacted", before, after);
        return result;
    }

    private static void reference(ObjectNode row, String name, Map<String, Integer> first) {
        if (!row.has(name)) return;
        String text = row.path(name).asText();
        Integer prior = first.putIfAbsent(text, row.path("序号").intValue());
        if (prior != null && text.length() > 5) {
            row.remove(name);
            row.put(name + "同序号", prior);
        }
    }

    JsonNode compact(JsonNode source) {
        if (source.isArray()) {
            var array = json.createArrayNode();
            for (var item : source) {
                var clean = compact(item);
                if (!empty(clean)) array.add(clean);
            }
            return array;
        }
        if (!source.isObject()) return source;
        var result = json.createObjectNode();
        source.properties().forEach(entry -> {
            JsonNode clean = compact(entry.getValue());
            if (!empty(clean)) result.set(entry.getKey(), clean);
        });
        if (result.has("structuredContent") && result.has("content")
                && samePayload(result.get("content"), result.get("structuredContent"))) {
            result.remove("structuredContent");
        }
        return result;
    }

    private static boolean empty(JsonNode value) {
        return value.isNull() || value.isTextual() && value.textValue().isBlank()
                || value.isContainerNode() && value.isEmpty();
    }

    private boolean samePayload(JsonNode content, JsonNode structured) {
        if (content.equals(structured)) return true;
        if (content.isArray() && content.size() == 1 && "text".equals(content.at("/0/type").asText())) {
            content = content.at("/0/text");
        }
        if (!content.isTextual()) return false;
        try {
            return structured.equals(json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(content.textValue()));
        } catch (IOException malformed) {
            return false; // A textual summary may omit business facts, keep both representations.
        }
    }
}
