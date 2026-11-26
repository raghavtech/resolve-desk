package com.resolvedesk.eval;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;

/** Ranking and answer metrics. Each returns null when it doesn't apply to a case, so averages skip it. */
public final class Metrics {
    private Metrics() {}

    /** Share of the relevant sources (grade 1 or more) found in the top k. */
    public static Double recall(List<String> ranked, Map<String, Integer> grades, int k) {
        long relevant = grades.values().stream().filter(g -> g > 0).count();
        if (relevant == 0) {
            return null;
        }
        long found = top(ranked, k).stream().filter(n -> grades.getOrDefault(n, 0) > 0).count();
        return (double) found / relevant;
    }

    /** 1 / rank of the first relevant source, or 0 when none was retrieved. */
    public static Double reciprocalRank(List<String> ranked, Map<String, Integer> grades) {
        if (grades.values().stream().noneMatch(g -> g > 0)) {
            return null;
        }
        for (int i = 0; i < ranked.size(); i++) {
            if (grades.getOrDefault(ranked.get(i), 0) > 0) {
                return 1.0 / (i + 1);
            }
        }
        return 0.0;
    }

    /** Graded nDCG@k with gain 2^grade − 1, so the current fix counts three times as much as a related one. */
    public static Double ndcg(List<String> ranked, Map<String, Integer> grades, int k) {
        List<Integer> ideal = grades.values().stream().filter(g -> g > 0).sorted((a, b) -> b - a).toList();
        if (ideal.isEmpty()) {
            return null;
        }
        double dcg = dcg(top(ranked, k), n -> grades.getOrDefault(n, 0));
        double idcg = dcg(top(ideal, k), g -> g);
        return dcg / idcg;
    }

    private static <T> double dcg(List<T> items, ToIntFunction<T> grade) {
        double sum = 0;
        for (int i = 0; i < items.size(); i++) {
            sum += (Math.pow(2, grade.applyAsInt(items.get(i))) - 1) / (Math.log(i + 2) / Math.log(2));
        }
        return sum;
    }

    /**
     * 1 when the best current fix (grade 2) ranks above every outdated source, 0 when an outdated one is higher or
     * the current fix wasn't found. Null when the case has no outdated sources of this kind to beat.
     */
    public static Double currentFirst(List<String> ranked, Map<String, Integer> grades, Set<String> outdated) {
        boolean hasCurrent = grades.values().stream().anyMatch(g -> g >= 2);
        if (!hasCurrent || outdated.isEmpty()) {
            return null;
        }
        for (String n : ranked) {
            if (grades.getOrDefault(n, 0) >= 2) {
                return 1.0;
            }
            if (outdated.contains(n)) {
                return 0.0;
            }
        }
        return 0.0;
    }

    /** Share of the top k taken by outdated sources. Null when nothing was retrieved. */
    public static Double staleShare(List<String> ranked, Set<String> outdated, int k) {
        List<String> top = top(ranked, k);
        if (top.isEmpty() || outdated.isEmpty()) {
            return null;
        }
        return (double) top.stream().filter(outdated::contains).count() / top.size();
    }

    /** Share of the current fixes (grade 2) that reached the prompt. */
    public static Double contextRecall(Collection<String> used, Map<String, Integer> grades) {
        long current = grades.values().stream().filter(g -> g >= 2).count();
        if (current == 0) {
            return null;
        }
        return (double) grades.entrySet().stream().filter(e -> e.getValue() >= 2 && used.contains(e.getKey())).count() / current;
    }

    /** Share of what reached the prompt that is relevant. Null when the prompt had no sources. */
    public static Double contextPrecision(Collection<String> used, Map<String, Integer> grades) {
        if (used.isEmpty()) {
            return null;
        }
        return (double) used.stream().filter(n -> grades.getOrDefault(n, 0) > 0).count() / used.size();
    }

    public static Double flag(boolean b) {
        return b ? 1.0 : 0.0;
    }

    private static final Pattern CITED = Pattern.compile("\\b[A-Z]{2,4}\\d{4,}\\b");

    /** Every source number the answer cites, in order, without repeats. */
    public static List<String> citations(String answer) {
        List<String> out = new ArrayList<>();
        var m = CITED.matcher(answer);
        while (m.find()) {
            if (!out.contains(m.group())) {
                out.add(m.group());
            }
        }
        return out;
    }

    /** Share of the phrases the answer contains. Each phrase may list alternatives as "a|b". */
    public static Double phraseCoverage(String answer, List<String> phrases) {
        if (phrases.isEmpty()) {
            return null;
        }
        return (double) phrases.stream().filter(p -> contains(answer, p)).count() / phrases.size();
    }

    /** The phrases the answer contains. */
    public static List<String> phrasesFound(String answer, List<String> phrases) {
        return phrases.stream().filter(p -> contains(answer, p)).toList();
    }

    static boolean contains(String text, String phrase) {
        String t = normalize(text);
        for (String alt : phrase.split("\\|")) {
            String a = normalize(alt);
            if (!a.isEmpty() && t.contains(a)) {
                return true;
            }
        }
        return false;
    }

    private static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT).replace('’', '\'').replaceAll("\\s+", " ").trim();
    }

    static <T> List<T> top(List<T> list, int k) {
        return list.subList(0, Math.min(k, list.size()));
    }

    /** Averages each metric over the cases where it applies. Keeps the order the metrics first appeared in. */
    public static Map<String, Double> mean(List<Map<String, Double>> perCase) {
        Map<String, double[]> acc = new LinkedHashMap<>();
        for (Map<String, Double> m : perCase) {
            m.forEach((key, v) -> {
                double[] a = acc.computeIfAbsent(key, x -> new double[2]);
                if (v != null) {
                    a[0] += v;
                    a[1]++;
                }
            });
        }
        Map<String, Double> out = new LinkedHashMap<>();
        acc.forEach((key, a) -> out.put(key, a[1] == 0 ? null : a[0] / a[1]));
        return out;
    }
}
