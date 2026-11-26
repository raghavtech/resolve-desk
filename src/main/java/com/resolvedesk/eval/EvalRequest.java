package com.resolvedesk.eval;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * What one evaluation run measures. Null fields take the defaults below.
 *
 * @param ablations        also run with each pipeline stage switched the other way (default true)
 * @param answers          generate an answer for each case and score it (default true)
 * @param judge            have a model grade each answer against the reference fix (default true, needs answers)
 * @param answerAblations  generate and score answers for every ablation too, which is much slower (default false)
 * @param kIncidents       cut-off for incident recall, nDCG and stale share (default 5)
 * @param kArticles        the same for articles (default 3)
 * @param caseIds          run only these golden cases
 * @param judgeModel       blank uses the answer model
 */
public record EvalRequest(Boolean ablations, Boolean answers, Boolean judge, Boolean answerAblations,
                          @Min(1) @Max(50) Integer kIncidents, @Min(1) @Max(50) Integer kArticles,
                          @Size(max = 200) List<String> caseIds, @Size(max = 200) String judgeModel) {

    public static EvalRequest defaults() {
        return new EvalRequest(null, null, null, null, null, null, null, null);
    }

    boolean runAblations() {
        return ablations == null || ablations;
    }

    boolean runAnswers() {
        return answers == null || answers;
    }

    boolean runJudge() {
        return runAnswers() && (judge == null || judge);
    }

    boolean runAnswerAblations() {
        return runAnswers() && answerAblations != null && answerAblations;
    }

    int incidentK() {
        return kIncidents == null ? 5 : kIncidents;
    }

    int articleK() {
        return kArticles == null ? 3 : kArticles;
    }
}
