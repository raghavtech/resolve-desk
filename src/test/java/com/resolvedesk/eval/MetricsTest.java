package com.resolvedesk.eval;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class MetricsTest {
    static final Map<String, Integer> GRADES = Map.of("A", 2, "B", 1);

    @Test
    void recallAndReciprocalRankCountAnyRelevantSource() {
        assertThat(Metrics.recall(List.of("X", "B", "A"), GRADES, 2)).isEqualTo(0.5);
        assertThat(Metrics.recall(List.of("X", "B", "A"), GRADES, 3)).isEqualTo(1.0);
        assertThat(Metrics.reciprocalRank(List.of("X", "B", "A"), GRADES)).isEqualTo(0.5);
        assertThat(Metrics.reciprocalRank(List.of("X"), GRADES)).isZero();
        // Nothing relevant to find: the metric doesn't apply, so averages skip the case.
        assertThat(Metrics.recall(List.of("X"), Map.of(), 5)).isNull();
        assertThat(Metrics.reciprocalRank(List.of("X"), Map.of())).isNull();
    }

    @Test
    void ndcgRewardsTheCurrentFixFirst() {
        assertThat(Metrics.ndcg(List.of("A", "B"), GRADES, 5)).isEqualTo(1.0);
        double swapped = Metrics.ndcg(List.of("B", "A"), GRADES, 5);
        // DCG = 1/1 + 3/log2(3); ideal = 3/1 + 1/log2(3).
        double expected = (1 + 3 / (Math.log(3) / Math.log(2))) / (3 + 1 / (Math.log(3) / Math.log(2)));
        assertThat(swapped).isCloseTo(expected, within(1e-9)).isLessThan(1);
        assertThat(Metrics.ndcg(List.of("X", "Y"), GRADES, 5)).isZero();
        assertThat(Metrics.ndcg(List.of("B"), Map.of("A", 2, "B", 1), 1)).isCloseTo(1.0 / 3, within(1e-9));
    }

    @Test
    void currentFirstNeedsTheCurrentFixAboveEveryOutdatedOne() {
        Set<String> old = Set.of("OLD");
        assertThat(Metrics.currentFirst(List.of("B", "A", "OLD"), GRADES, old)).isEqualTo(1.0);
        assertThat(Metrics.currentFirst(List.of("OLD", "A"), GRADES, old)).isEqualTo(0.0);
        assertThat(Metrics.currentFirst(List.of("A"), GRADES, old)).isEqualTo(1.0);
        assertThat(Metrics.currentFirst(List.of("B", "X"), GRADES, old)).isEqualTo(0.0);
        assertThat(Metrics.currentFirst(List.of("A"), GRADES, Set.of())).isNull();
        assertThat(Metrics.staleShare(List.of("OLD", "A", "X", "Y"), old, 2)).isEqualTo(0.5);
    }

    @Test
    void contextMetrics() {
        Map<String, Integer> grades = Map.of("KB1", 2, "INC1", 2, "INC2", 1);
        assertThat(Metrics.contextRecall(List.of("KB1", "INC2"), grades)).isEqualTo(0.5);
        assertThat(Metrics.contextPrecision(List.of("KB1", "INC2", "INC9", "INC8"), grades)).isEqualTo(0.5);
        assertThat(Metrics.contextPrecision(List.of(), grades)).isNull();
    }

    @Test
    void answerTextChecksIgnoreCaseSpacingAndAcceptAlternatives() {
        String answer = "Uninstall AnyConnect, then install  globalprotect from Self Service [INC0010003] [KB0010001] [INC0010003].";
        assertThat(Metrics.citations(answer)).containsExactly("INC0010003", "KB0010001");
        assertThat(Metrics.phraseCoverage(answer, List.of("GlobalProtect", "Company Portal|Self Service", "gp.acme.example")))
                .isCloseTo(2.0 / 3, within(1e-9));
        assertThat(Metrics.phrasesFound(answer, List.of("software share", "install GlobalProtect"))).containsExactly("install GlobalProtect");
        assertThat(Metrics.phraseCoverage(answer, List.of())).isNull();
    }

    @Test
    void meanSkipsCasesWhereAMetricDoesNotApply() {
        Map<String, Double> a = new java.util.LinkedHashMap<>();
        a.put("x", 1.0);
        a.put("y", null);
        Map<String, Double> b = new java.util.LinkedHashMap<>();
        b.put("x", 0.0);
        b.put("y", 0.5);
        Map<String, Double> m = Metrics.mean(List.of(a, b));
        assertThat(m).containsEntry("x", 0.5).containsEntry("y", 0.5);
        assertThat(m.keySet()).containsExactly("x", "y");
        Map<String, Double> none = new java.util.HashMap<>();
        none.put("z", null);
        assertThat(Metrics.mean(List.of(none))).containsEntry("z", null);
    }
}
