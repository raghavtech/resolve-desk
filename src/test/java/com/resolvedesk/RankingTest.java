package com.resolvedesk;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.search.Fusion;
import com.resolvedesk.search.Mmr;
import org.apache.lucene.search.ScoreDoc;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RankingTest {
    private static ScoreDoc[] docs(float... docThenScore) {
        ScoreDoc[] out = new ScoreDoc[docThenScore.length / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = new ScoreDoc((int) docThenScore[i * 2], docThenScore[i * 2 + 1]);
        }
        return out;
    }

    @Test
    void rrfRewardsDocumentsFoundByBothRetrievers() {
        AppSettings.Retrieval cfg = new AppSettings.Retrieval();
        List<Fusion.Fused> out = Fusion.fuse(docs(1, 50, 2, 40), docs(3, 0.9f, 2, 0.8f), cfg);
        assertThat(out.get(0).doc).isEqualTo(2);
        assertThat(out.get(0).keywordRank).isEqualTo(2);
        assertThat(out.get(0).vectorRank).isEqualTo(2);
        assertThat(out).hasSize(3);
    }

    @Test
    void rrfWeightsShiftTheOrder() {
        AppSettings.Retrieval cfg = new AppSettings.Retrieval();
        cfg.keywordWeight = 0;
        cfg.vectorWeight = 1;
        assertThat(Fusion.fuse(docs(1, 50), docs(3, 0.9f), cfg).get(0).doc).isEqualTo(3);
        cfg.keywordWeight = 1;
        cfg.vectorWeight = 0;
        assertThat(Fusion.fuse(docs(1, 50), docs(3, 0.9f), cfg).get(0).doc).isEqualTo(1);
    }

    @Test
    void weightedFusionUsesNormalizedScoresNotRawBm25() {
        AppSettings.Retrieval cfg = new AppSettings.Retrieval();
        cfg.fusion = AppSettings.FusionMethod.WEIGHTED;
        // A BM25 score of 500 must not swamp a cosine score of 0.9.
        List<Fusion.Fused> out = Fusion.fuse(docs(1, 500, 2, 100), docs(2, 0.9f, 1, 0.1f), cfg);
        assertThat(out.get(0).score).isLessThanOrEqualTo(2.0);
        assertThat(out.get(0).score).isEqualTo(out.get(1).score);
    }

    @Test
    void mmrPrefersAVariedPassageOverANearDuplicate() {
        double[] relevance = {1.0, 0.95, 0.6};
        List<float[]> vectors = Arrays.asList(new float[] {1, 0}, new float[] {1, 0.01f}, new float[] {0, 1});
        assertThat(Mmr.select(relevance, vectors, 0.5, 2)).containsExactly(0, 2);
        assertThat(Mmr.select(relevance, vectors, 1.0, 2)).containsExactly(0, 1);
    }

    @Test
    void mmrCopesWithMissingVectorsAndTies() {
        assertThat(Mmr.select(new double[] {1, 1}, Arrays.asList(null, null), 0.5, 5)).hasSize(2);
    }
}
