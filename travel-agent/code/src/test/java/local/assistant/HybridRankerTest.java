package local.assistant;

import org.junit.jupiter.api.Test;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

class HybridRankerTest {
    private HybridRanker.Result rank(double[] words, double[] vectors) {
        return HybridRanker.rank("hybrid", words, new VectorIndex.Scores(vectors, 1024, null),
                "example", 0.4, 3);
    }

    @Test
    void fusesOneBasedRanksRatherThanAddingUnrelatedScoreScales() {
        // The largest BM25 score and the largest cosine both lose to the child in both lists.
        var ranking = rank(new double[]{0, 0, 1.5, 1_000_000}, new double[]{.99, .89, .80, .10});
        var best = ranking.candidates().getFirst();
        assertEquals(2, best.index());
        assertEquals(2, best.bm25Rank());
        assertEquals(3, best.vectorRank());
        assertEquals(1.0 / 62 + 1.0 / 63, best.rrfScore(), 1e-12);
        assertEquals(60, ranking.recall().rrfK());
        assertEquals(2, ranking.recall().bm25Count());
        assertEquals(3, ranking.recall().vectorCount());
        assertEquals(1, ranking.recall().overlap());
        assertEquals(4, ranking.candidates().size());
        var one = ranking.candidates().get(1);
        assertEquals(0, one.index());
        assertNull(one.bm25Rank());
        assertEquals(1.0 / 61, one.rrfScore(), 1e-12);
    }

    @Test
    void tiesAndThresholdAreDeterministic() {
        var results = rank(new double[]{3, 0, 1, 0}, new double[]{.39, .5, -.5, .4});
        assertEquals(java.util.List.of(1, 0, 3, 2),
                results.candidates().stream().map(HybridRanker.Candidate::index).toList());
        assertEquals(0.4, results.candidates().get(2).cosine());
        assertNull(results.candidates().get(1).cosine());
        var strong = rank(null, new double[]{.9, .45});
        assertEquals(.72, strong.recall().vectorCutoff(), 1e-9);
        assertEquals(1, strong.candidates().size());
        var dual = rank(new double[]{2, 1}, new double[]{.7, .8});
        assertEquals(0, dual.candidates().getFirst().index());
    }

    @Test
    void boundsEachRouteAndNeverGivesAnAbsentDocumentPoints() {
        double[] words = new double[100], vectors = new double[100];
        Arrays.fill(words, 1);
        Arrays.fill(vectors, .5);
        var result = rank(words, vectors);
        assertEquals(24, result.candidates().size());
        assertEquals(24, result.recall().overlap());
        assertEquals(2.0 / 84, result.candidates().getLast().score(), 1e-12);
        assertTrue(rank(new double[]{0}, new double[]{.39}).candidates().isEmpty());
    }
}
