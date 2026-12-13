package local.assistant;

import java.io.IOException;
import java.util.*;
import java.util.function.IntFunction;

/** The cross-encoder sees query/child pairs. RRF remains available for comparison and failover. */
interface Reranker extends AutoCloseable {
    int WINDOW = 12;
    record Status(String model, boolean available, boolean loaded, boolean defaultEnabled, String message) {
        Status(String model, boolean available, boolean loaded, boolean defaultEnabled) {
            this(model, available, loaded, defaultEnabled, "");
        }
    }
    record Trace(boolean requested, boolean applied, String model, int count, long micros, String warning) {}
    record Ranked(HybridRanker.Candidate candidate, int originalRank, int finalRank, Double logit) {}
    record Result(List<Ranked> matches, Trace trace) {}

    Status status();
    default void warmUp() {}
    double[] logits(String query, List<String> passages) throws IOException;
    default void close() {}

    static Status statusOf(Reranker model) {
        return model == null ? new Status("", false, false, false) : model.status();
    }

    static Result apply(Reranker model, Boolean enabled, String query, List<HybridRanker.Candidate> ranked,
                        IntFunction<String> passage) {
        Status state = statusOf(model);
        boolean requested = enabled == null ? state.defaultEnabled() : enabled;
        int n = Math.min(ranked.size(), WINDOW);
        List<Ranked> order = new ArrayList<>();
        for (int i = 0; i < ranked.size(); i++) order.add(new Ranked(ranked.get(i), i + 1, i + 1, null));
        if (!requested || n == 0) return new Result(order, new Trace(requested, false, state.model(), 0, 0, null));
        if (model == null || !state.available()) {
            return new Result(order, new Trace(true, false, state.model(), 0, 0, "未安装重排模型，已保留召回顺序。"));
        }
        long started = System.nanoTime();
        try {
            var texts = ranked.subList(0, n).stream().map(c -> passage.apply(c.index())).toList();
            double[] logits = model.logits(query, texts);
            if (logits == null || logits.length != n || !Arrays.stream(logits).allMatch(Double::isFinite)) {
                throw new IOException("Invalid reranker output");
            }
            List<Ranked> head = new ArrayList<>(order.subList(0, n));
            head.sort(Comparator.comparingDouble((Ranked x) -> logits[x.originalRank - 1]).reversed());
            for (int i = 0; i < n; i++) {
                Ranked r = head.get(i);
                order.set(i, new Ranked(r.candidate, r.originalRank, i + 1, logits[r.originalRank - 1]));
            }
            return new Result(order, new Trace(true, true, state.model(), n, (System.nanoTime() - started) / 1000, null));
        } catch (IOException | RuntimeException | LinkageError e) {
            return new Result(order, new Trace(true, false, state.model(), 0, (System.nanoTime() - started) / 1000,
                    "重排暂不可用，已保留召回顺序。"));
        }
    }
}
