package com.resolvedesk.agent;

import com.resolvedesk.incident.IncidentQuery;
import com.resolvedesk.incident.IncidentSearchResult;
import com.resolvedesk.incident.ResolutionService;
import com.resolvedesk.ollama.LlmCallListener;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Writes one run's execution trace as it happens. Registered as the Ollama call observer for the run, so model calls
 * made anywhere, including query rewriting inside the search, land in the trace with the stage that caused them.
 */
final class Tracer implements LlmCallListener {
    /** For code paths that run outside a traced run. */
    static final Tracer NONE = new Tracer(null, null, null, Instant::now);

    private final AgentTraceStore store;
    private final String ticket;
    private final String runId;
    private final Supplier<Instant> clock;
    private volatile String stage = "RUN";
    private final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

    Tracer(AgentTraceStore store, String ticket, String runId, Supplier<Instant> clock) {
        this.store = store;
        this.ticket = ticket;
        this.runId = runId;
        this.clock = clock;
    }

    void stage(String s) {
        stage = s;
    }

    String stage() {
        return stage;
    }

    /** Model calls made so far in this run. */
    int calls() {
        return calls.get();
    }

    @Override
    public void call(String model, String system, String user, int maxTokens, String reply, long millis, String error) {
        calls.incrementAndGet();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("model", model);
        d.put("maxTokens", maxTokens);
        d.put("system", system);
        d.put("prompt", user);
        d.put("response", reply);
        d.put("error", error);
        d.put("promptChars", user == null ? 0 : user.length());
        d.put("responseChars", reply == null ? 0 : reply.length());
        String purpose = purpose(system, user);
        add(AgentTrace.Kind.LLM, purpose, error != null ? "Failed: " + error
                : model + " · " + d.get("promptChars") + " chars in, " + d.get("responseChars") + " chars out", millis, d);
    }

    static String purpose(String system, String user) {
        String s = system == null ? "" : system;
        if (s.startsWith("You triage")) {
            return "Triage: classify the ticket";
        }
        if (s.startsWith("You turn service desk tickets into search queries")) {
            return "Query rewriting and expansion";
        }
        if (s.startsWith("You are the explorer")) {
            return "Explorer: write the plan";
        }
        if (s.startsWith("You are the critic")) {
            return user != null && user.contains("The search found no") ? "Critic: suggest research queries"
                    : "Critic: score the plan";
        }
        return "Model call";
    }

    /** A RAG search: what went in, every stage, every scored result, and the context the model will read. */
    void search(String title, IncidentQuery q, ResolutionService.Prepared p, long millis) {
        IncidentSearchResult r = p.result();
        Map<String, Object> d = new LinkedHashMap<>();
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("shortDescription", q.shortDescription());
        input.put("description", q.description());
        input.put("category", q.category());
        input.put("product", q.product());
        input.put("location", q.location());
        input.put("excludeNumber", q.excludeNumber());
        input.put("extraQueries", q.extraQueries() == null ? List.of() : q.extraQueries());
        d.put("input", input);
        d.put("queries", r.queries());
        d.put("expansions", r.expansions());
        List<Map<String, Object>> stages = new ArrayList<>();
        r.trace().forEach(s -> stages.add(map("name", s.name(), "results", s.results(), "millis", s.millis(), "detail", s.detail())));
        d.put("stages", stages);
        d.put("warnings", r.warnings());
        d.put("scoring", r.scoring());
        d.put("coverage", r.knowledge());

        List<Map<String, Object>> articles = new ArrayList<>();
        for (IncidentSearchResult.ArticleHit a : r.articles()) {
            Map<String, Object> m = map("rank", a.rank(), "relevanceRank", a.relevanceRank(), "number", a.number(),
                    "title", a.title(), "updatedAt", a.updatedAt(), "ageDays", round(a.ageDays()),
                    "keywordRank", a.keywordRank(), "vectorRank", a.vectorRank(), "matchedQueries", a.matchedQueries(),
                    "expansionMatch", a.expansionMatch(), "fusedScore", round(a.fusedScore()),
                    "rerankScore", a.rerankScore() == null ? null : round(a.rerankScore()), "relevance", round(a.relevance()),
                    "metadataMatch", a.metadataMatch(), "recency", round(a.recency()), "score", round(a.score()));
            m.put("inContext", p.usedArticles().contains(a.number()));
            articles.add(m);
        }
        d.put("articles", articles);

        List<Map<String, Object>> incidents = new ArrayList<>();
        for (IncidentSearchResult.Hit h : r.hits()) {
            Map<String, Object> m = map("rank", h.rank(), "relevanceRank", h.relevanceRank(), "number", h.number(),
                    "shortDescription", h.shortDescription(), "resolvedAt", h.resolvedAt(), "ageDays", round(h.ageDays()),
                    "keywordRank", h.keywordRank(), "vectorRank", h.vectorRank(), "matchedQueries", h.matchedQueries(),
                    "expansionMatch", h.expansionMatch(), "fusedScore", round(h.fusedScore()),
                    "rerankScore", h.rerankScore() == null ? null : round(h.rerankScore()), "relevance", round(h.relevance()),
                    "metadataMatch", h.metadataMatch(), "recency", round(h.recency()), "score", round(h.score()));
            m.put("inContext", p.usedIncidents().contains(h.number()));
            m.put("supersededBy", p.supersededBy().get(h.number()));
            m.put("heldBack", p.heldBack().contains(h.number()));
            String mergedInto = p.sameFix().entrySet().stream().filter(e -> e.getValue().contains(h.number()))
                    .map(Map.Entry::getKey).findFirst().orElse(null);
            m.put("sameFixAs", mergedInto);
            incidents.add(m);
        }
        d.put("incidents", incidents);

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("ticket", p.ticket());
        context.put("articles", p.articles());
        context.put("incidents", p.incidents());
        context.put("chars", p.contextChars());
        context.put("charsBefore", p.contextCharsBefore());
        context.put("trimmed", p.contextTrimmed());
        d.put("context", context);

        String summary = r.queries().size() + " queries"
                + (r.expansions().isEmpty() ? "" : ", " + r.expansions().size() + " expansions")
                + " → " + r.articles().size() + " articles, " + r.hits().size() + " incidents; "
                + p.usedArticles().size() + " + " + p.usedIncidents().size() + " in context"
                + (r.knowledge().covered() ? "; " + r.knowledge().bestArticle() + " covers it" : "; no article covers it");
        add(AgentTrace.Kind.SEARCH, title, summary, millis, d);
    }

    void decision(String title, String summary, Map<String, Object> data) {
        add(AgentTrace.Kind.DECISION, title, summary, 0, data);
    }

    void action(String title, String summary, long millis, Map<String, Object> data) {
        add(AgentTrace.Kind.ACTION, title, summary, millis, data);
    }

    void note(String title, String summary, Map<String, Object> data) {
        add(AgentTrace.Kind.NOTE, title, summary, 0, data);
    }

    private void add(AgentTrace.Kind kind, String title, String summary, long millis, Map<String, Object> data) {
        if (store == null) {
            return;
        }
        try {
            store.append(ticket, runId, kind, stage, title, summary, clock.get(), millis, data);
        } catch (RuntimeException e) {
            // Tracing must never break the run it describes.
        }
    }

    /** A map from alternating keys and values that, unlike Map.of, allows nulls and keeps order. */
    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private static double round(double v) {
        return Math.round(v * 10000) / 10000.0;
    }
}
