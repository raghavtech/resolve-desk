package com.resolvedesk.agent;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Everything one AI specialist run did, step by step, with inputs and outputs: every model call's exact prompt and
 * raw reply, every RAG search with its queries and scored results, every policy check and action. Support staff
 * only. Kept apart from {@link AgentRun}, which stays small, because prompts and search results are large.
 */
public class AgentTrace {
    public enum Kind {
        /** A model call: prompt in, raw reply out. */
        LLM,
        /** A RAG search: queries in, scored articles and incidents and the prompt context out. */
        SEARCH,
        /** A decision made in code from earlier outputs: triage, routing, critic verdict, policy. */
        DECISION,
        /** Something done to a system: an action and its verification, a comment, a hand-off. */
        ACTION,
        NOTE
    }

    /**
     * @param stage   which part of the flow: RUN, TRIAGE, ROUTING, SEARCH, EXPLORER, CRITIC, RESEARCH 1, POLICY…
     * @param summary one line for the collapsed view
     * @param data    the full detail, as plain maps and lists
     */
    public record Entry(int seq, String stage, Kind kind, String title, String summary, Instant at, long millis,
                        Map<String, Object> data) {}

    public String runId;
    public String ticket;
    public String trigger;
    public Instant startedAt;
    public List<Entry> entries = new ArrayList<>();
}
