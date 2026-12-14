package local.assistant;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** CPU-only BGE cross-encoder. One session per application, with bounded batches. */
final class OnnxReranker implements Reranker {
    private static final Logger log = LoggerFactory.getLogger(OnnxReranker.class);
    private static final String NAME = "bge-reranker-base";
    private static final String MODEL_SHA = "46a1bb4cf46ff1e300d27589d620141fbf04fc0eaf8e7bb6dea5e044475ff387";
    private static final String TOKENIZER_SHA = "14917dd757b81bc44d4af6b028367351702656670c1954e055dabdfcf21593cf";
    private static final int BATCH = 4;
    private final Path weights, vocabulary;
    private final boolean defaultEnabled;
    private volatile OrtSession session;
    private HuggingFaceTokenizer tokenizer;
    private OrtEnvironment environment;
    private volatile long failedAt;
    private boolean closed;

    OnnxReranker(Path directory, boolean defaultEnabled) {
        weights = directory.resolve("model_int8.onnx");
        vocabulary = directory.resolve("tokenizer.json");
        this.defaultEnabled = defaultEnabled;
    }

    public Status status() {
        boolean available = session != null || Files.isRegularFile(weights) && Files.isRegularFile(vocabulary);
        return new Status(NAME, available, session != null, defaultEnabled && available,
                failedAt == 0 ? "" : "BGE 暂不可用，请检查模型文件及本机运行环境。");
    }

    public void warmUp() {
        if (!status().defaultEnabled()) return;
        Thread.ofPlatform().daemon().name("bge-warmup").start(() -> {
            try {
                logits("差旅", List.of("差旅制度"));
            } catch (IOException ignored) {
                // logits records the failure and retries on a later query. Startup remains usable.
            }
        });
    }

    private static void verify(Path file, String expected) throws IOException {
        try (var input = Files.newInputStream(file)) {
            var hash = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = input.read(buf)) != -1) hash.update(buf, 0, n);
            if (!expected.equals(HexFormat.of().formatHex(hash.digest()))) throw new IOException("BGE checksum mismatch");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void load() throws IOException, OrtException {
        if (session != null) return;
        verify(vocabulary, TOKENIZER_SHA);
        verify(weights, MODEL_SHA);
        environment = OrtEnvironment.getEnvironment();
        var encoder = HuggingFaceTokenizer.builder().optTokenizerPath(vocabulary)
                .optAddSpecialTokens(true).optTruncation(true).optMaxLength(512).optPadding(false).build();
        try (var options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(Math.min(4, Runtime.getRuntime().availableProcessors()));
            options.setInterOpNumThreads(1);
            var opened = environment.createSession(weights.toAbsolutePath().toString(), options);
            tokenizer = encoder;
            session = opened;
        } finally {
            if (session == null) encoder.close();
        }
    }

    public synchronized double[] logits(String query, List<String> passages) throws IOException {
        if (closed) throw new IOException("Reranker closed");
        if (failedAt != 0 && System.nanoTime() - failedAt < 15_000_000_000L) throw new IOException("Reranker unavailable");
        try {
            load();
            double[] scores = new double[passages.size()];
            for (int start = 0; start < scores.length; start += BATCH) {
                int count = Math.min(BATCH, scores.length - start);
                var encodings = new Encoding[count];
                int columns = 0;
                for (int i = 0; i < count; i++) {
                    encodings[i] = tokenizer.encode(query, passages.get(start + i));
                    columns = Math.max(columns, encodings[i].getIds().length);
                }
                if (columns < 1 || columns > 512) throw new IOException("Invalid BGE sequence length");
                long[][] ids = new long[count][columns], attention = new long[count][columns];
                for (int i = 0; i < count; i++) {
                    long[] tokens = encodings[i].getIds();
                    System.arraycopy(tokens, 0, ids[i], 0, tokens.length);
                    Arrays.fill(ids[i], tokens.length, columns, 1L); // XLM-R <pad>
                    Arrays.fill(attention[i], 0, tokens.length, 1L);
                }
                try (var input = OnnxTensor.createTensor(environment, ids);
                     var mask = OnnxTensor.createTensor(environment, attention);
                     var output = session.run(Map.of("input_ids", input, "attention_mask", mask))) {
                    float[][] raw = (float[][]) output.get(0).getValue();
                    if (raw.length != count) throw new IOException("Invalid BGE output size");
                    for (int i = 0; i < count; i++) scores[start + i] = raw[i][0];
                }
            }
            failedAt = 0;
            return scores;
        } catch (OrtException | RuntimeException | LinkageError | IOException e) {
            failedAt = System.nanoTime();
            log.warn("BGE rerank failed ({}). Keeping original recall order.", e.getClass().getSimpleName());
            throw new IOException("BGE rerank failed", e);
        }
    }

    public synchronized void close() {
        closed = true;
        if (session != null) {
            try { session.close(); }
            catch (OrtException e) { log.warn("Could not close ONNX session"); }
            session = null;
        }
        if (tokenizer != null) tokenizer.close();
    }
}
