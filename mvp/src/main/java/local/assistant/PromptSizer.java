package local.assistant;

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Plain text only. Never substitute an estimate for a model-reported token count. */
final class PromptSizer implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(PromptSizer.class);
    private static final String SHA256 = "5f9e4d4901a92b997e463c1f46055088b6cca5ca61a6522d1b9f64c4bb81cb42";
    private HuggingFaceTokenizer tokenizer;

    PromptSizer() {}

    PromptSizer(String model, Path path) {
        if (!model.equalsIgnoreCase("qwen3.5:9b") || !Files.isRegularFile(path)) return;
        try {
            if (Files.size(path) != 12807982 || !SHA256.equals(KnowledgeBase.digest(Files.readAllBytes(path)))) {
                throw new IOException("Unexpected tokenizer checksum");
            }
            tokenizer = HuggingFaceTokenizer.newInstance(path,
                    Map.of("addSpecialTokens", "false", "padding", "false", "truncation", "false"));
        } catch (IOException | RuntimeException | LinkageError e) {
            log.warn("Qwen tokenizer unavailable ({}). Using approximate text sizes.", e.getClass().getSimpleName());
        }
    }

    String name() { return tokenizer == null ? "heuristic" : "qwen3.5-9b"; }

    int count(String text) {
        if (text.isEmpty()) return 0;
        if (tokenizer != null) return tokenizer.encode(text, false, false).getIds().length;
        // Conservative fallback for mixed Chinese / English when no matching tokenizer is installed.
        int size = 0, latin = 0;
        for (int i = 0; i < text.length();) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (c < 128 && Character.isLetter(c)) {
                if (latin++ % 3 == 0) size++;
            } else {
                latin = 0;
                size += c > 0xffff ? 3 : 1;
            }
        }
        return size;
    }

    @Override public void close() {
        if (tokenizer != null) tokenizer.close();
    }
}
