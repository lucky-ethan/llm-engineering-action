package local.assistant;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.*;

import java.io.IOException;
import java.util.Optional;

/** Only applies to typed classifier output. Never parses instructions into executable SQL or Cypher. */
final class StructuredOutput {
    private final ObjectReader strict;
    private final ObjectReader tolerant;

    StructuredOutput(ObjectMapper json) {
        strict = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        tolerant = strict.with(JsonReadFeature.ALLOW_TRAILING_COMMA.mappedFeature())
                .with(JsonReadFeature.ALLOW_UNQUOTED_FIELD_NAMES.mappedFeature())
                .with(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS.mappedFeature())
                .with(JsonReadFeature.ALLOW_SINGLE_QUOTES.mappedFeature());
    }

    Optional<JsonNode> object(String text) {
        if (text==null || text.length()>12000) return Optional.empty();
        try {
            JsonNode value=strict.readTree(text);
            if (value!=null && value.isObject()) return Optional.of(value);
            if (value!=null && value.isTextual()) text=value.textValue();
        } catch (IOException ignored) {}
        String input=text.strip().replaceAll("(?i)^\\x60{3}(json)?\\s*|\\s*\\x60{3}$","").strip();
        int open=input.indexOf('{'), end=input.lastIndexOf('}');
        if (open>=0 && end>open) input=input.substring(open,end+1);
        var clean=new StringBuilder();
        char quote=0;
        boolean escaped=false;
        for (int i=0;i<input.length();i++) {
            char c=input.charAt(i);
            if (quote==0) {
                if (c=='“' || c=='”' || c=='"') {
                    quote=c=='"'?'"':'”'; c='"';
                } else if (c=='：') c=':';
                else if (c=='，') c=',';
            } else if (escaped) escaped=false;
            else if (c=='\\') escaped=true;
            else if (c==quote) { c='"'; quote=0; }
            clean.append(c);
        }
        if (open<0 && end<0) clean.insert(0,'{').append('}');
        try {
            var result=tolerant.readTree(clean.toString());
            return Optional.ofNullable(result).filter(JsonNode::isObject);
        } catch (IOException bad) { return Optional.empty(); }
    }
}
