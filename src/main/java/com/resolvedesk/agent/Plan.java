package com.resolvedesk.agent;

import java.util.List;

/**
 * The explorer's resolution plan.
 *
 * @param interpretation what the problem is and its likely cause, for support staff
 * @param summary        one sentence for the requester
 * @param question       a clarifying question for the requester, when the ticket is too vague to plan from
 * @param source         "llm", or "fallback" when the model failed and the plan came from the best article
 * @param unknownCites   cited numbers that weren't among the retrieved sources
 */
public record Plan(String interpretation, String summary, String question, List<Step> steps, String source,
                   List<String> unknownCites) {

    public enum Type { ACTION, USER, AGENT }

    /** @param action the action id, for ACTION steps */
    public record Step(Type type, String text, String action, List<String> cites) {}

    public List<Step> of(Type type) {
        return steps.stream().filter(s -> s.type() == type).toList();
    }

    public boolean hasQuestion() {
        return question != null && !question.isBlank();
    }
}
