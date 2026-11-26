package com.resolvedesk.search;

import java.util.ArrayList;
import java.util.List;

/** Maximal marginal relevance: trades a little relevance for variety among the selected passages. */
public final class Mmr {
    private Mmr() {}

    /** Returns indexes into the input lists in selection order. A null vector counts as unlike every other passage. */
    public static List<Integer> select(double[] relevance, List<float[]> vectors, double lambda, int k) {
        double max = Double.NEGATIVE_INFINITY;
        double min = Double.POSITIVE_INFINITY;
        for (double r : relevance) {
            max = Math.max(max, r);
            min = Math.min(min, r);
        }
        List<Integer> remaining = new ArrayList<>();
        for (int i = 0; i < relevance.length; i++) {
            remaining.add(i);
        }
        List<Integer> selected = new ArrayList<>();
        while (selected.size() < k && !remaining.isEmpty()) {
            int best = -1;
            double bestScore = Double.NEGATIVE_INFINITY;
            for (int candidate : remaining) {
                double rel = max == min ? 1 : (relevance[candidate] - min) / (max - min);
                double redundancy = 0;
                for (int s : selected) {
                    redundancy = Math.max(redundancy, cosine(vectors.get(candidate), vectors.get(s)));
                }
                double score = lambda * rel - (1 - lambda) * redundancy;
                if (score > bestScore) {
                    bestScore = score;
                    best = candidate;
                }
            }
            selected.add(best);
            remaining.remove(Integer.valueOf(best));
        }
        return selected;
    }

    static double cosine(float[] a, float[] b) {
        if (a == null || b == null) {
            return 0;
        }
        double dot = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return na == 0 || nb == 0 ? 0 : dot / Math.sqrt(na * nb);
    }
}
