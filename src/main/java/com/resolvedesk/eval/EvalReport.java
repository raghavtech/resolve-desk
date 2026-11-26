package com.resolvedesk.eval;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * One evaluation run: the metrics with the current settings, the same metrics with each stage switched the other
 * way, and what happened on every golden case.
 */
public record EvalReport(String id, Instant startedAt, long totalMillis, Setup setup, Map<String, String> glossary,
                         Variant baseline, List<Variant> ablations, List<CaseResult> cases, List<String> warnings) {

    /**
     * @param stages each pipeline stage and whether it was on in the baseline
     */
    public record Setup(int cases, int goldenSetVersion, int kIncidents, int kArticles, boolean answers, boolean judge,
                        String answerModel, String judgeModel, String rewriteModel, String embeddingModel,
                        String reranker, boolean rerankerAvailable, Map<String, String> stages) {}

    /**
     * @param stage   the stage this variant switched, or null for the baseline
     * @param skipped true when switching it would change nothing, such as reranking without a downloaded model
     * @param delta   each metric minus the baseline's
     */
    public record Variant(String id, String label, String stage, boolean skipped, String note,
                          Map<String, Double> metrics, Map<String, Double> delta, long millis) {}

    /** One retrieved source, as the golden set judges it. */
    public record Ranked(String number, int grade, boolean outdated, double score, double relevance) {}

    public record Answer(String text, List<String> cited, List<String> unknownCitations, List<String> stepsFound,
                         List<String> stepsMissing, List<String> forbiddenFound, boolean abstained,
                         Integer judgeScore, String judgeReason, long millis) {}

    /**
     * @param covered    whether search judged the issue documented by a published article
     * @param documented whether the golden set says it is
     * @param context    the sources that reached the prompt
     */
    public record CaseResult(String id, String shortDescription, List<Ranked> incidents, List<Ranked> articles,
                             boolean covered, boolean documented, List<String> context, Map<String, Double> metrics,
                             Answer answer, List<String> warnings) {}
}
