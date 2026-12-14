package local.assistant;

import java.util.*;
import java.util.stream.IntStream;

/** Two independent child rankings. Parent expansion must run only after rank fusion. */
public final class HybridRanker {
    static final int RRF_K = 60;

    public record Recall(String requested, String used, String model, int dimensions, double minCosine,
                         double vectorCutoff, int window,
                         int bm25Count, int vectorCount, int overlap, Integer rrfK, String warning,
                         String vectorBackend, String databaseWarning) {}
    record Candidate(int index, double score, Integer bm25Rank, Double bm25Score,
                     Integer vectorRank, Double cosine, Double rrfScore) {}
    record Result(List<Candidate> candidates, Recall recall) {}

    static String mode(String mode) {
        if (mode == null) return "hybrid";
        return switch (mode) {
            case "bm25", "vector", "hybrid" -> mode;
            default -> throw new IllegalArgumentException("retrievalMode 仅支持 hybrid、bm25 或 vector。");
        };
    }

    static int window(int limit) { return Math.max(24, 5 * limit); }

    static Result rank(String requested, double[] lexical, VectorIndex.Scores vectors, String model,
                       double minCosine, int limit) {
        String warning = vectors == null ? null : vectors.error();
        String used = warning == null ? requested : requested.equals("hybrid") ? "bm25" : "none";
        boolean hybrid = used.equals("hybrid");
        int window = window(limit);
        double[] cosine = vectors == null ? null : vectors.values();
        // With a strong match, suppress weak neighbours that share only the broad topic.
        double cutoff = cosine == null ? minCosine : Math.max(minCosine, 0.8 * Arrays.stream(cosine).max().orElse(0));
        Map<Integer, Integer> words = new LinkedHashMap<>();
        Map<Integer, Integer> semantic = new LinkedHashMap<>();
        if (hybrid || used.equals("bm25")) words = top(lexical, 0, window);
        if (hybrid || used.equals("vector")) semantic = top(cosine, cutoff, window);
        var union = new LinkedHashSet<>(words.keySet());
        union.addAll(semantic.keySet());
        List<Candidate> ranked = new ArrayList<>(union.size());
        for (int i : union) {
            Integer b = words.get(i);
            Integer v = semantic.get(i);
            double score = hybrid ? reciprocal(b) + reciprocal(v) : b != null ? lexical[i] : cosine[i];
            ranked.add(new Candidate(i, score, b, b == null ? null : lexical[i],
                    v, v == null ? null : cosine[i], hybrid ? score : null));
        }
        // Single-route hits can tie at exactly the same rank. Prefer semantic matches over incidental
        // word overlap in that case. Ties between dual-route candidates keep their BM25 ordering.
        ranked.sort(Comparator.comparingDouble(Candidate::score).reversed()
                .thenComparingInt(c -> c.vectorRank() == null ? 1 : 0));
        var recall = new Recall(requested, used, model, vectors == null ? 0 : vectors.dimensions(), minCosine,
                cutoff, window, words.size(), semantic.size(), words.size() + semantic.size() - union.size(),
                hybrid ? RRF_K : null, warning, vectors == null ? "none" : vectors.backend(),
                vectors == null ? null : vectors.databaseWarning());
        return new Result(ranked, recall);
    }

    private static double reciprocal(Integer rank) {
        return rank == null ? 0 : 1.0 / (RRF_K + rank);
    }

    private static Map<Integer, Integer> top(double[] scores, double minimum, int window) {
        Map<Integer, Integer> ranks = new LinkedHashMap<>();
        if (scores != null) {
            IntStream.range(0, scores.length).filter(i -> scores[i] > 0 && scores[i] >= minimum).boxed()
                    .sorted(Comparator.<Integer>comparingDouble(i -> scores[i]).reversed()).limit(window)
                    .forEachOrdered(i -> ranks.put(i, ranks.size() + 1));
        }
        return ranks;
    }

    private HybridRanker() {}
}
