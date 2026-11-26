package com.resolvedesk.search;

import com.resolvedesk.config.AppSettings;
import org.apache.lucene.search.ScoreDoc;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Merges the keyword and vector rankings into one list. */
public final class Fusion {
    private Fusion() {}

    public static final class Fused {
        public final int doc;
        public Integer keywordRank;
        public Float keywordScore;
        public Integer vectorRank;
        public Float vectorScore;
        public double score;

        Fused(int doc) {
            this.doc = doc;
        }
    }

    public static List<Fused> fuse(ScoreDoc[] keyword, ScoreDoc[] vector, AppSettings.Retrieval cfg) {
        Map<Integer, Fused> merged = new LinkedHashMap<>();
        double[] keywordNorm = normalize(keyword);
        for (int i = 0; i < keyword.length; i++) {
            Fused f = merged.computeIfAbsent(keyword[i].doc, Fused::new);
            f.keywordRank = i + 1;
            f.keywordScore = keyword[i].score;
            f.score += contribution(cfg, cfg.keywordWeight, i, keywordNorm[i]);
        }
        double[] vectorNorm = normalize(vector);
        for (int i = 0; i < vector.length; i++) {
            Fused f = merged.computeIfAbsent(vector[i].doc, Fused::new);
            f.vectorRank = i + 1;
            f.vectorScore = vector[i].score;
            f.score += contribution(cfg, cfg.vectorWeight, i, vectorNorm[i]);
        }
        List<Fused> out = new ArrayList<>(merged.values());
        out.sort(Comparator.comparingDouble((Fused f) -> f.score).reversed().thenComparingInt(f -> f.doc));
        return out;
    }

    private static double contribution(AppSettings.Retrieval cfg, double weight, int rank, double normalized) {
        return cfg.fusion == AppSettings.FusionMethod.RRF
                ? weight / (cfg.rrfK + rank + 1)
                : weight * normalized;
    }

    private static double[] normalize(ScoreDoc[] docs) {
        double[] out = new double[docs.length];
        if (docs.length == 0) {
            return out;
        }
        double max = Double.NEGATIVE_INFINITY;
        double min = Double.POSITIVE_INFINITY;
        for (ScoreDoc d : docs) {
            max = Math.max(max, d.score);
            min = Math.min(min, d.score);
        }
        for (int i = 0; i < docs.length; i++) {
            out[i] = max == min ? 1 : (docs[i].score - min) / (max - min);
        }
        return out;
    }
}
