package com.resolvedesk.agent;

import java.util.List;

/**
 * The critic's verdict on a plan.
 *
 * @param score       the final confidence, 1 to 5: the lower of the evidence cap and the model's score
 * @param evidenceCap the most the retrieval evidence allows, whatever the model thinks
 * @param llmScore    the model's own score, or null if it didn't answer
 * @param gaps        what the sources don't cover, according to the critic
 * @param searchFor   short search queries that might fill those gaps, for the next research loop
 */
public record Critique(int score, int evidenceCap, Integer llmScore, List<Signal> signals, List<String> issues,
                       List<String> strengths, List<String> gaps, List<String> searchFor) {

    /** True when a vague ticket, not missing sources, holds the score down. More searching won't help that. */
    public boolean vagueTicket() {
        return signals.stream().anyMatch(s -> !s.ok() && "Ticket detail".equals(s.name()));
    }

    /** One piece of evidence. A failed signal with a cap limits the score to that cap. */
    public record Signal(String name, boolean ok, String detail, Integer cap) {}
}
