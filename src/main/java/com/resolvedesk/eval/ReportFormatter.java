package com.resolvedesk.eval;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Renders a report as Markdown, for the Maven profile's console output and for reading in a browser. */
public final class ReportFormatter {
    private ReportFormatter() {}

    /** Metrics where a smaller number is better, so a negative delta is an improvement. */
    private static final List<String> LOWER_IS_BETTER = List.of("stale@", "unusableLeak", "context.outdated",
            "context.chars", "citesOutdated", "answer.forbidden", "privacy.leak", "access.leak");

    public static boolean lowerIsBetter(String metric) {
        return LOWER_IS_BETTER.stream().anyMatch(metric::contains);
    }

    public static String markdown(EvalReport r) {
        StringBuilder out = new StringBuilder();
        EvalReport.Setup s = r.setup();
        out.append("# ResolveDesk evaluation ").append(r.id()).append("\n\n");
        out.append(String.format(Locale.ROOT, "%d golden cases (set v%d), %.1f s. Embeddings %s, reranker %s%s, answers %s%s.%n%n",
                s.cases(), s.goldenSetVersion(), r.totalMillis() / 1000.0, s.embeddingModel(), s.reranker(),
                s.rerankerAvailable() ? "" : " (not downloaded)", s.answers() ? s.answerModel() : "off",
                s.judge() ? ", judge " + s.judgeModel() : ""));
        List<String> on = new ArrayList<>();
        s.stages().forEach((k, v) -> on.add(k + " " + v));
        out.append("Stages: ").append(String.join(", ", on)).append(".\n\n");
        for (String w : r.warnings()) {
            out.append("> ").append(w).append("\n");
        }
        if (!r.warnings().isEmpty()) {
            out.append("\n");
        }

        out.append("## Baseline\n\n| Metric | Value | Meaning |\n| --- | ---: | --- |\n");
        r.baseline().metrics().forEach((k, v) -> out.append("| ").append(k).append(" | ").append(value(k, v))
                .append(" | ").append(r.glossary().getOrDefault(k, "")).append(" |\n"));

        if (!r.ablations().isEmpty()) {
            List<String> keys = new ArrayList<>(r.baseline().metrics().keySet());
            keys.remove("context.chars");
            out.append("\n## Ablations\n\nEach row switches one stage and shows the change from the baseline. ")
                    .append("✓ marks a change for the better, ✗ for the worse.\n\n| Variant |");
            keys.forEach(k -> out.append(" ").append(k).append(" |"));
            out.append("\n| --- |");
            keys.forEach(k -> out.append(" ---: |"));
            out.append("\n");
            for (EvalReport.Variant v : r.ablations()) {
                out.append("| ").append(v.label()).append(" |");
                if (v.skipped()) {
                    out.append(" skipped: ").append(v.note()).append(" |");
                    keys.stream().skip(1).forEach(k -> out.append(" |"));
                } else {
                    keys.forEach(k -> out.append(" ").append(delta(k, v.delta().get(k))).append(" |"));
                }
                out.append("\n");
            }
        }

        out.append("\n## Cases\n\n| Case | Top incidents | Top articles | Covered | Context | nDCG | Judge |\n")
                .append("| --- | --- | --- | --- | --- | ---: | ---: |\n");
        for (EvalReport.CaseResult c : r.cases()) {
            Double ndcg = c.metrics().get("incidents.ndcg@" + s.kIncidents());
            out.append("| ").append(c.id()).append(" | ").append(ranked(c.incidents(), 3)).append(" | ")
                    .append(ranked(c.articles(), 2)).append(" | ")
                    .append(c.covered() == c.documented() ? (c.covered() ? "yes" : "no") : (c.covered() ? "yes ✗" : "no ✗"))
                    .append(" | ").append(c.context().isEmpty() ? "–" : String.join(" ", c.context()))
                    .append(" | ").append(value("", ndcg)).append(" | ")
                    .append(c.answer() == null || c.answer().judgeScore() == null ? "–" : c.answer().judgeScore())
                    .append(" |\n");
        }
        out.append("\nIn the case table, ★ is the current fix, + a related source and ⌛ an outdated one.\n");
        return out.toString();
    }

    private static String ranked(List<EvalReport.Ranked> list, int n) {
        if (list.isEmpty()) {
            return "–";
        }
        List<String> out = new ArrayList<>();
        for (EvalReport.Ranked x : list.subList(0, Math.min(n, list.size()))) {
            out.add(x.number() + (x.grade() >= 2 ? "★" : x.grade() == 1 ? "+" : x.outdated() ? "⌛" : ""));
        }
        return String.join(" ", out);
    }

    private static String value(String key, Double v) {
        if (v == null) {
            return "–";
        }
        if (key.equals("context.chars")) {
            return String.format(Locale.ROOT, "%,.0f", v);
        }
        return String.format(Locale.ROOT, key.equals("answer.judge") ? "%.2f" : "%.3f", v);
    }

    private static String delta(String key, Double d) {
        if (d == null) {
            return "–";
        }
        if (Math.abs(d) < 0.0005) {
            return "0";
        }
        boolean better = lowerIsBetter(key) ? d < 0 : d > 0;
        return String.format(Locale.ROOT, "%+.3f %s", d, better ? "✓" : "✗");
    }
}
