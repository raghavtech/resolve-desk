package com.resolvedesk.agent;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.experience.ExperienceService;
import com.resolvedesk.experience.Playbook;
import com.resolvedesk.experience.Recognition;
import com.resolvedesk.incident.IncidentIndex;
import com.resolvedesk.incident.IncidentQuery;
import com.resolvedesk.incident.IncidentSearchResult;
import com.resolvedesk.incident.ResolutionService;
import com.resolvedesk.incident.Viewer;
import com.resolvedesk.incident.Ticket;
import com.resolvedesk.incident.TicketJournal;
import com.resolvedesk.incident.TicketService;
import com.resolvedesk.incident.TriageService;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.org.Directory;
import com.resolvedesk.org.Person;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * The AI specialist's resolver: it owns a ticket from pickup to outcome and runs the other agents in a fixed order.
 * The control flow is code, not the model's choice, so every path is predictable and testable:
 *
 * <pre>
 * triage → route to a support group, assigned to the AI specialist in it → explorer (RAG search, plan) → critic (score 1–5) → [revise once] →
 *   question for the requester, or
 *   score below approval → hand off to a person, or
 *   policy gate per action → run and verify / wait for approval → resolve, or steps to the requester
 * </pre>
 *
 * Runs one ticket at a time on its own thread, since the local model serves one request at a time anyway.
 */
@Service
public class ResolverAgent {
    private static final Logger log = LoggerFactory.getLogger(ResolverAgent.class);

    private final SettingsService settings;
    private final IncidentIndex index;
    private final TicketService tickets;
    private final TicketJournal journal;
    private final Directory directory;
    private final ResolutionService resolution;
    private final TriageService triage;
    private final Explorer explorer;
    private final Critic critic;
    private final Policy policy;
    private final Remediation remediation;
    private final AgentRunStore runs;
    private final AgentTraceStore traces;
    private final com.resolvedesk.experience.ExperienceService experience;
    /** Files on the ticket; the ends of text logs go to the explorer as context. Null in some tests. */
    private final com.resolvedesk.incident.TicketAttachments attachments;
    /** The trace of the run this thread is working on, so helpers can add to it without passing it around. */
    private final ThreadLocal<Tracer> current = new ThreadLocal<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ai-specialist");
        t.setDaemon(true);
        return t;
    });
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private Supplier<Instant> clock = Instant::now;

    public ResolverAgent(SettingsService settings, IncidentIndex index, TicketService tickets, TicketJournal journal,
                         Directory directory, ResolutionService resolution, TriageService triage, Explorer explorer,
                         Critic critic, Policy policy, Remediation remediation, AgentRunStore runs,
                         AgentTraceStore traces, com.resolvedesk.experience.ExperienceService experience,
                         com.resolvedesk.incident.TicketAttachments attachments) {
        this.attachments = attachments;
        this.settings = settings;
        this.index = index;
        this.tickets = tickets;
        this.journal = journal;
        this.directory = directory;
        this.resolution = resolution;
        this.triage = triage;
        this.explorer = explorer;
        this.critic = critic;
        this.policy = policy;
        this.remediation = remediation;
        this.runs = runs;
        this.traces = traces;
        this.experience = experience;
    }

    private Tracer tracer() {
        Tracer t = current.get();
        return t == null ? Tracer.NONE : t;
    }

    /**
     * Runs the body with a trace for the given run: model calls anywhere on this thread, including inside the search,
     * are recorded, and helpers add their own entries through {@link #tracer()}.
     */
    private <T> T traced(String ticket, String runId, String trigger, java.util.function.Supplier<T> body) {
        traces.start(ticket, runId, trigger, clock.get());
        Tracer tracer = new Tracer(traces, ticket, runId, clock);
        Tracer previous = current.get();
        current.set(tracer);
        try (OllamaClient.Scope scope = OllamaClient.observe(tracer)) {
            return body.get();
        } finally {
            if (previous == null) {
                current.remove();
            } else {
                current.set(previous);
            }
        }
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    void setClock(Supplier<Instant> clock) {
        this.clock = clock;
    }

    public boolean busy(String number) {
        return queued.contains(number);
    }

    /** Queues the ticket. Returns false if it is already queued or the AI specialist is off. */
    public boolean submit(String number, String trigger) {
        if (!settings.get().agent.enabled || !queued.add(number)) {
            return false;
        }
        worker.submit(() -> {
            try {
                process(number, trigger);
            } catch (RuntimeException e) {
                log.error("AI specialist failed on {}", number, e);
            } finally {
                queued.remove(number);
            }
        });
        return true;
    }

    /** Set while a run may not take account actions, such as on a call with account actions turned off. */
    private final ThreadLocal<Boolean> noActions = ThreadLocal.withInitial(() -> false);

    /** Like {@link #process(String, String)}; with {@code allowActions} false, every action is skipped. */
    public AgentRun process(String number, String trigger, boolean allowActions) {
        noActions.set(!allowActions);
        try {
            return process(number, trigger);
        } finally {
            noActions.remove();
        }
    }

    /** Runs synchronously. Public for tests and for callers that already run on a worker. */
    public AgentRun process(String number, String trigger) {
        Ticket ticket = index.get(number);
        if (ticket == null || ticket.state().done()) {
            return null;
        }
        String runId = UUID.randomUUID().toString();
        return traced(number, runId, trigger, () -> doProcess(ticket, trigger, runId));
    }

    private AgentRun doProcess(Ticket t, String trigger, String runId) {
        String number = t.number();
        AppSettings.Agent cfg = settings.get().agent;
        String model = cfg.model.isBlank() ? settings.get().generation.model : cfg.model;
        Tracer tr = tracer();
        AgentRun run = new AgentRun();
        run.id = runId;
        run.ticket = number;
        run.trigger = trigger;
        run.startedAt = clock.get();
        save(run);
        try {
            step(run, AgentRun.Role.RESOLVER, "Picked up the ticket", "Reason: " + trigger, 0);
            tr.note("Run started", "Reason: " + trigger, Tracer.map("ticket", t.number(), "category", t.category(),
                    "subCategory", t.subCategory(), "priority", t.priority(), "shortDescription", t.shortDescription(),
                    "description", t.description(), "requesterId", t.requesterId(), "product", t.product(),
                    "location", t.location(), "model", model, "settings", cfg));

            long started = System.currentTimeMillis();
            if (t.subCategory() != null && t.priority() != null) {
                tr.stage("TRIAGE");
                tr.decision("Triage already done", t.category() + " › " + t.subCategory() + " · " + t.priority()
                        + ", set when the ticket was filed (the new-ticket form's prediction, or a person)",
                        Tracer.map("category", t.category(), "subCategory", t.subCategory(), "priority", t.priority()));
            }
            if (t.subCategory() == null || t.priority() == null) {
                tr.stage("TRIAGE");
                TriageService.Triage triaged = triage.predict(t.shortDescription(), t.description(), t.category().name());
                tr.decision("Triage result", triaged.category() + " › " + triaged.subCategory() + " · " + triaged.priority()
                        + " (" + triaged.impact() + " impact × " + triaged.urgency() + " urgency) · " + triaged.confidence()
                        + " confidence · " + triaged.source(), Tracer.map("triage", triaged,
                        "kept", Tracer.map("subCategory", t.subCategory(), "priority", t.priority()),
                        "matrix", "impact + urgency: 4 → P1, 3 → P2, 2 → P3, 0–1 → P4"));
                TriageService.Triage tr0 = triaged;
                run.triage = tr0;
                t = tickets.setTriage(number, t.subCategory() != null ? t.subCategory() : tr0.subCategory(),
                        t.priority() != null ? t.priority() : tr0.priority());
                step(run, AgentRun.Role.RESOLVER, "Triaged", t.category() + " › " + t.subCategory() + " · "
                        + t.priority() + " " + t.priority().label + " (" + tr0.impact().name().toLowerCase(Locale.ROOT)
                        + " impact, " + tr0.urgency().name().toLowerCase(Locale.ROOT) + " urgency). " + tr0.reason(),
                        System.currentTimeMillis() - started);
            }

            // Routed to the group that owns this kind of problem, and worked by the AI specialist in that group first.
            // A hand-off stays in the same group and goes to one of its people.
            String group = Routing.group(t.category(), t.subCategory());
            // A restricted case goes only to a group that may see it, so the hand-off can't widen who reads it.
            if (t.access().restricted() && t.access().groups().stream().noneMatch(group::equalsIgnoreCase)) {
                group = t.access().groups().get(0);
            }
            t = tickets.assign(number, Ticket.State.IN_PROGRESS, group, Directory.AI_ID);
            tr.stage("ROUTING");
            tr.decision("Routed to " + group, t.category() + " › " + t.subCategory() + " → " + group
                    + ", assigned to the AI specialist", Tracer.map("category", t.category(), "subCategory", t.subCategory(),
                    "group", group, "assignee", Directory.AI_ID, "humanMembers",
                    directory.members(group).stream().map(Person::name).toList()));
            step(run, AgentRun.Role.RESOLVER, "Routed to " + group, "Assigned to the AI specialist in " + group
                    + ". If it can't resolve the ticket, one of the group's people takes over.", 0);

            Explorer.Hint hint = recognise(run, t);
            if (hint != null && run.recognition.path() == Recognition.Path.REFLEX) {
                Playbook pb = experience.playbook(run.recognition.playbookId());
                if (pb != null) {
                    return reflex(run, t, pb, cfg, model);
                }
            }

            String conversation = conversation(number);
            started = System.currentTimeMillis();
            String replies = requesterReplies(number);
            IncidentQuery query = ticketQuery(t, replies);
            if (hint != null) {
                // The playbook already knows what the problem is: no model rewrite, and its title searches alongside.
                query = query.withoutRewrite().withExtraQueries(List.of(hint.title()));
            }
            tr.stage("SEARCH");
            // The AI answers the requester, so it searches with their access: it can't learn from, cite or
            // paraphrase a restricted case they couldn't open themselves.
            Viewer asRequester = Viewer.of(directory.get(t.requesterId()));
            ResolutionService.Prepared p = resolution.prepare(query, asRequester);
            tr.search("RAG search", query, p, System.currentTimeMillis() - started);
            IncidentSearchResult r = p.result();
            run.sources = sources(p);
            step(run, AgentRun.Role.EXPLORER, "Searched knowledge articles and past incidents",
                    p.empty() ? "Nothing relevant found."
                            : p.usedArticles().size() + " articles and " + p.usedIncidents().size() + " incidents in context"
                            + (r.knowledge().covered() ? "; " + r.knowledge().bestArticle() + " covers this issue" : "; no article covers it")
                            + (p.supersededBy().isEmpty() ? "" : "; " + p.supersededBy().size() + " outdated incidents superseded")
                            + (hint != null ? "; searched with the playbook's title too, no rewriting"
                            : r.queries().size() > 1 ? "; " + (r.queries().size() - 1) + " rewritten queries" : ""),
                    System.currentTimeMillis() - started);

            started = System.currentTimeMillis();
            tr.stage("EXPLORER");
            Plan plan = relabel(explorer.plan(t, p, conversation, List.of(), hint, cfg, model), hint);
            tr.decision("Plan", describe(plan), Tracer.map("plan", plan, "conversation", conversation, "playbookHint", hint));
            step(run, AgentRun.Role.EXPLORER, hint == null ? "Wrote a plan" : "Wrote a plan from the playbook", describe(plan),
                    System.currentTimeMillis() - started);
            started = System.currentTimeMillis();
            String request = (t.problemText() + "\n" + replies).trim();
            tr.stage("CRITIC");
            Critique c = critic.review(t, request, p, plan, model);
            tr.decision("Critic verdict: " + c.score() + "/5", "Evidence cap " + c.evidenceCap()
                    + (c.llmScore() == null ? ", no model score" : ", model said " + c.llmScore()), Tracer.map("critique", c));
            step(run, AgentRun.Role.CRITIC, "Scored the plan " + c.score() + "/5", describe(c), System.currentTimeMillis() - started);

            // Research loops: while the score is too low to act on, search again for what the critic says is missing,
            // re-plan from everything found, and re-score. The best attempt wins, so a loop can't make things worse.
            List<String> firstRewrites = p.result().queries().size() > 1
                    ? List.copyOf(p.result().queries().subList(1, p.result().queries().size())) : List.of();
            ResolutionService.Prepared bestP = p;
            Plan bestPlan = plan;
            Critique bestC = c;
            List<String> researched = new ArrayList<>();
            java.util.Set<String> seenSources = new java.util.HashSet<>(p.known());
            boolean research = true;
            if (hint != null) {
                // An Assisted playbook skips research. If its plan still scores too low, the playbook didn't fit this
                // ticket, so the run researches as usual, without the hint.
                boolean fellBack = c.score() < cfg.autoMinScore && !c.vagueTicket() && cfg.researchLoops > 0;
                String note = fellBack ? "The playbook's plan scored " + c.score() + "/5, below " + cfg.autoMinScore
                        + ", so it didn't fit this ticket. Researching as usual."
                        : "Research loops skipped: the playbook guided the plan.";
                run.playbook = new AgentRun.PlaybookUse(run.recognition.playbookId(), hint.title(),
                        run.recognition.path(), fellBack, note);
                tr.decision(fellBack ? "Playbook didn't fit: falling back" : "Playbook path: no research", note,
                        Tracer.map("playbook", run.playbook, "score", c.score(), "autoMinScore", cfg.autoMinScore));
                step(run, AgentRun.Role.RESOLVER, fellBack ? "The playbook didn't fit" : "Followed the playbook", note, 0);
                int score = c.score();
                learn(() -> experience.used(number, experience.playbook(run.recognition.playbookId()),
                        run.recognition.path(), fellBack, score));
                research = fellBack;
            }
            while (research && run.revisions < cfg.researchLoops && bestC.score() < cfg.autoMinScore && !c.vagueTicket()) {
                List<String> next = researchQueries(c, researched);
                tr.stage("RESEARCH " + (run.revisions + 1));
                tr.decision("Research queries", next.isEmpty() ? "Nothing new to search for" : String.join(" | ", next),
                        Tracer.map("fromSearchFor", c.searchFor(), "fromGaps", c.gaps(), "alreadySearched", List.copyOf(researched),
                                "next", next, "reason", "Score " + bestC.score() + " is below " + cfg.autoMinScore));
                if (next.isEmpty()) {
                    step(run, AgentRun.Role.RESOLVER, "Stopped researching", "The critic named no new gaps to search for.", 0);
                    break;
                }
                run.revisions++;
                researched.addAll(next);
                started = System.currentTimeMillis();
                // The first search's rewrites still apply, so they're reused rather than asking the model again.
                List<String> extra = new ArrayList<>(firstRewrites);
                extra.addAll(researched);
                IncidentQuery researchQuery = query.withoutRewrite().withExtraQueries(List.copyOf(extra));
                ResolutionService.Prepared p2 = resolution.prepare(researchQuery, asRequester);
                tr.search("Research search " + run.revisions, researchQuery, p2, System.currentTimeMillis() - started);
                long found = p2.known().stream().filter(n -> !seenSources.contains(n)).count();
                seenSources.addAll(p2.known());
                step(run, AgentRun.Role.EXPLORER, "Research loop " + run.revisions + " of " + cfg.researchLoops,
                        "Searched for: " + String.join(" | ", next) + ". " + (found == 0 ? "No new sources."
                                : found + " new sources; " + p2.usedArticles().size() + " articles and "
                                + p2.usedIncidents().size() + " incidents in context."), System.currentTimeMillis() - started);
                List<String> feedback = new ArrayList<>(c.issues());
                c.gaps().forEach(g -> feedback.add("Missing: " + g));
                started = System.currentTimeMillis();
                Plan plan2 = explorer.plan(t, p2, conversation, feedback, cfg, model);
                tr.decision("Plan", describe(plan2), Tracer.map("plan", plan2, "feedbackFromCritic", feedback));
                step(run, AgentRun.Role.EXPLORER, "Rewrote the plan", describe(plan2), System.currentTimeMillis() - started);
                started = System.currentTimeMillis();
                c = critic.review(t, request, p2, plan2, model);
                tr.decision("Critic verdict: " + c.score() + "/5", "Evidence cap " + c.evidenceCap()
                        + (c.llmScore() == null ? ", no model score" : ", model said " + c.llmScore()), Tracer.map("critique", c));
                step(run, AgentRun.Role.CRITIC, "Scored loop " + run.revisions + ": " + c.score() + "/5", describe(c),
                        System.currentTimeMillis() - started);
                run.research.add(new AgentRun.Research(run.revisions, next, found, c.score()));
                if (c.score() >= bestC.score()) {
                    bestP = p2;
                    bestPlan = plan2;
                    bestC = c;
                }
            }
            if (run.revisions > 0) {
                tr.stage("RESOLVER");
                tr.decision("Kept the best attempt: " + bestC.score() + "/5", run.revisions + " research loops",
                        Tracer.map("scores", run.research.stream().map(AgentRun.Research::score).toList(),
                                "firstScore", run.steps.isEmpty() ? null : c.score()));
                p = bestP;
                plan = bestPlan;
                c = bestC;
                run.sources = sources(p);
                step(run, AgentRun.Role.RESOLVER, "Kept the best attempt: " + c.score() + "/5",
                        run.revisions + " research loops run.", 0);
            }
            run.plan = plan;
            run.critique = c;
            save(run);

            return conclude(run, t, plan, c, p.empty(), request, cfg);
        } catch (RuntimeException e) {
            log.warn("AI specialist run on {} failed", number, e);
            run.error = String.valueOf(e.getMessage());
            step(run, AgentRun.Role.RESOLVER, "Failed", run.error, 0);
            tracer().stage("ERROR");
            tracer().note("Run failed", run.error, Tracer.map("exception", e.getClass().getName(), "message", run.error));
            Ticket current = index.get(number);
            if (current != null && !current.state().done()) {
                handOff(run, current, "The AI specialist hit an error: " + run.error);
            }
            run.status = AgentRun.Status.FAILED;
            save(run);
            return run;
        }
    }

    /**
     * Gives each planned step the role a person set for the same step in the playbook. A step matches when it shares
     * most of its words with a playbook step. Actions and steps the playbook doesn't have keep the planner's label.
     */
    static Plan relabel(Plan plan, Explorer.Hint hint) {
        if (hint == null || hint.roles() == null || plan.steps().isEmpty()) {
            return plan;
        }
        List<Plan.Step> steps = new ArrayList<>();
        for (Plan.Step s : plan.steps()) {
            Plan.Type role = null;
            double best = 0.5;
            if (s.type() != Plan.Type.ACTION && s.text() != null) {
                Set<String> a = words(s.text());
                for (int i = 0; i < hint.steps().size(); i++) {
                    Set<String> b = words(hint.steps().get(i));
                    long shared = a.stream().filter(b::contains).count();
                    double overlap = a.isEmpty() || b.isEmpty() ? 0 : (double) shared / Math.min(a.size(), b.size());
                    if (overlap >= best) {
                        best = overlap;
                        role = hint.roles().get(i);
                    }
                }
            }
            steps.add(role == null || role == s.type() ? s : new Plan.Step(role, s.text(), s.action(), s.cites()));
        }
        return new Plan(plan.interpretation(), plan.summary(), plan.question(), steps, plan.source(), plan.unknownCites());
    }

    private static Set<String> words(String text) {
        Set<String> out = new java.util.HashSet<>();
        for (String w : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (w.length() >= 3) {
                out.add(w);
            }
        }
        return out;
    }

    /** The ticket's own words and the requester's replies, as a search. */
    private static IncidentQuery ticketQuery(Ticket t, String replies) {
        String description = t.description() == null ? "" : t.description();
        return new IncidentQuery(t.shortDescription(),
                replies.isEmpty() ? description : (description + "\n" + replies).trim(), t.category().name(),
                null, null, null, null, null, t.number(), t.product(), t.location(), null);
    }

    /**
     * The fast path: a trusted playbook's actions and steps become the plan, with no search, no critic and no model
     * call. The playbook's record stands in for the critic's score at the automatic level, and the policy gate still
     * decides every action. Some runs are then spot-checked against the full pipeline.
     */
    private AgentRun reflex(AgentRun run, Ticket t, Playbook pb, AppSettings.Agent cfg, String model) {
        String number = t.number();
        Tracer tr = tracer();
        tr.stage("REFLEX");
        long started = System.currentTimeMillis();
        Plan plan = reflexPlan(pb, t);
        String request = (t.problemText() + "\n" + requesterReplies(number)).trim();
        String record = String.format(Locale.ROOT, "%d fixes, %.0f%% success; every gut-check passed", pb.successes,
                pb.successRate() * 100);
        Critique c = new Critique(cfg.autoMinScore, 5, null,
                List.of(new Critique.Signal("Playbook record", true, record, null)), List.of(),
                List.of("Reflex playbook " + pb.id), List.of(), List.of());
        run.plan = plan;
        run.critique = c;
        run.sources = new AgentRun.Sources(pb.sources.stream().filter(n -> n.startsWith("KB")).toList(),
                pb.sources.stream().filter(n -> !n.startsWith("KB")).toList(), null, 0);
        run.playbook = new AgentRun.PlaybookUse(pb.id, pb.title, Recognition.Path.REFLEX, false,
                "Reflex: applied the playbook without searching, planning or a critic. " + record + ".");
        tr.decision("Reflex plan from " + pb.id, describe(plan), Tracer.map("playbook", pb.id, "plan", plan, "score", c.score()));
        step(run, AgentRun.Role.RESOLVER, "Applied the playbook", describe(plan) + ". " + run.playbook.note(),
                System.currentTimeMillis() - started);
        learn(() -> experience.used(number, pb, Recognition.Path.REFLEX, false, c.score()));
        conclude(run, t, plan, c, false, request, cfg);
        spotCheck(run, t, pb, request, cfg, model);
        return run;
    }

    /**
     * The playbook as a plan: its learned actions first, then its steps. A staff step that an action already does is
     * left out, and a step whose doer isn't known goes to staff, since it came from resolution notes.
     */
    static Plan reflexPlan(Playbook pb, Ticket t) {
        List<String> cites = pb.sources.stream().limit(3).toList();
        List<Action> actions = pb.actions.stream().map(Action::byId)
                .filter(a -> a != null && a.appliesTo(t.category())).toList();
        List<Plan.Step> steps = new ArrayList<>();
        actions.forEach(a -> steps.add(new Plan.Step(Plan.Type.ACTION, a.label, a.id, cites)));
        for (Playbook.Step s : pb.steps) {
            Plan.Type type = "USER".equals(s.type()) ? Plan.Type.USER : Plan.Type.AGENT;
            if (type == Plan.Type.AGENT && actions.stream().anyMatch(a -> a.mentionedIn(s.text()))) {
                continue;
            }
            steps.add(new Plan.Step(type, s.text(), null, cites));
        }
        Explorer.supplement(steps, t);
        String summary = pb.summary == null || pb.summary.isBlank() ? "This is a problem we've fixed before." : pb.summary;
        return new Plan("Recognised as \"" + pb.title + "\". " + (pb.summary == null ? "" : pb.summary), summary, null,
                steps, "playbook", List.of());
    }

    /**
     * Runs the full pipeline for a Reflex ticket without touching the ticket, and compares. Model calls made here are
     * kept out of the run's own count, so the fast path's cost stays visible.
     */
    private void spotCheck(AgentRun run, Ticket t, Playbook pb, String request, AppSettings.Agent cfg, String model) {
        double rate = settings.get().playbooks.spotCheckRate;
        if (rate <= 0 || (rate < 1 && java.util.concurrent.ThreadLocalRandom.current().nextDouble() >= rate)) {
            return;
        }
        String number = t.number();
        Tracer tr = tracer();
        int before = tr.calls();
        long started = System.currentTimeMillis();
        try {
            tr.stage("SPOT CHECK");
            IncidentQuery query = ticketQuery(t, requesterReplies(number));
            ResolutionService.Prepared p = resolution.prepare(query, Viewer.of(directory.get(t.requesterId())));
            tr.search("Spot check search", query, p, System.currentTimeMillis() - started);
            Plan full = explorer.plan(t, p, conversation(number), List.of(), cfg, model);
            Critique c = critic.review(t, request, p, full, model);
            // An extra action counts only if the ticket gives reason for it; small models add stray ones.
            List<String> actions = full.of(Plan.Type.ACTION).stream().map(Plan.Step::action)
                    .filter(id -> pb.actions.contains(id) || Action.byId(id).mentionedIn(request)).distinct().toList();
            List<String> sources = full.steps().stream().flatMap(s -> s.cites().stream()).distinct().toList();
            List<String> texts = full.steps().stream().map(s -> s.type() == Plan.Type.ACTION
                    ? Action.byId(s.action()).done() : s.text()).toList();
            ExperienceService.SpotCheck sc = experience.spotCheck(number, pb.id, actions, sources, texts,
                    c.score() >= cfg.approvalMinScore);
            run.spotCheck = sc;
            run.spotCheckCalls = tr.calls() - before;
            tr.decision(sc.inconclusive() ? "Spot check inconclusive" : sc.agreed() ? "Spot check agreed" : "Spot check disagreed",
                    sc.detail(), Tracer.map("fullPlan", full, "critique", c, "playbook", pb.id));
            step(run, AgentRun.Role.CRITIC, sc.inconclusive() ? "Spot check: inconclusive" : sc.agreed()
                    ? "Spot check: the full pipeline agreed" : "Spot check: the full pipeline disagreed", sc.detail(),
                    System.currentTimeMillis() - started);
            if (!sc.agreed() && !sc.inconclusive()) {
                aiNote(number, "Spot check on the Reflex playbook " + pb.id + " (" + pb.title + "): " + sc.detail()
                        + " The playbook is held at Assisted until someone reviews it on the Playbooks page.", "spotcheck");
            }
        } catch (RuntimeException e) {
            log.warn("Spot check on {} failed", number, e);
            run.spotCheckCalls = tr.calls() - before;
            save(run);
        }
    }

    /**
     * The end of a run, whichever path planned it: ask when unsure, hand off what the AI can't do, put every
     * action through the policy gate, then resolve or give the requester their steps.
     *
     * @param noSources nothing relevant was found, which changes the hand-off reason
     */
    private AgentRun conclude(AgentRun run, Ticket t, Plan plan, Critique c, boolean noSources, String request,
                              AppSettings.Agent cfg) {
        String number = t.number();
        Tracer tr = tracer();
        // A question from the explorer means it isn't sure what's wrong. Unless the plan is confident, asking beats guessing.
        if (plan.hasQuestion() && (plan.steps().isEmpty() || c.score() < cfg.autoMinScore)
                && questionsAsked(number) < cfg.maxQuestions) {
            ask(run, t, plan.question());
            return run;
        }
        if (plan.steps().isEmpty()) {
            handOff(run, t, noSources ? "No knowledge article or similar incident matches this ticket."
                    : "The sources didn't give a plan for this ticket.");
            return run;
        }
        if (c.score() < cfg.approvalMinScore) {
            handOff(run, t, "The critic scored the plan " + c.score() + "/5, too low to give the requester.");
            return run;
        }

        for (Plan.Step s : plan.of(Plan.Type.ACTION)) {
            Action a = Action.byId(s.action());
            tr.stage("POLICY");
            if (noActions.get()) {
                AgentRun.ActionRecord off = new AgentRun.ActionRecord();
                off.action = a.id;
                off.label = a.label;
                off.decision = Policy.Outcome.SKIP;
                off.reason = com.resolvedesk.call.CallService.NO_ACTIONS;
                off.status = AgentRun.ActionStatus.SKIPPED;
                off.at = clock.get();
                run.actions.add(off);
                tr.decision("Policy: " + a.label + " → SKIP", off.reason, Tracer.map("action", a.id));
                step(run, AgentRun.Role.REMEDIATION, a.label + ": skipped", off.reason, 0);
                continue;
            }
            Policy.Decision d = policy.decide(a, t, request, c.score(), cfg);
            tr.decision("Policy: " + a.label + " → " + d.outcome(), d.reason(), Tracer.map("action", a.id,
                    "target", t.requesterId(), "score", c.score(), "checks", d.checks(), "outcome", d.outcome()));
            AgentRun.ActionRecord rec = new AgentRun.ActionRecord();
            rec.action = a.id;
            rec.label = a.label;
            rec.decision = d.outcome();
            rec.checks = d.checks();
            rec.reason = d.reason();
            rec.at = clock.get();
            run.actions.add(rec);
            switch (d.outcome()) {
                case AUTO -> execute(run, t, rec, a, Directory.AI_ID, cfg);
                case APPROVAL -> {
                    rec.status = AgentRun.ActionStatus.PENDING_APPROVAL;
                    step(run, AgentRun.Role.REMEDIATION, a.label + ": needs approval", d.reason(), 0);
                }
                case SKIP -> {
                    rec.status = AgentRun.ActionStatus.SKIPPED;
                    step(run, AgentRun.Role.REMEDIATION, a.label + ": skipped", d.reason(), 0);
                }
                case BLOCKED -> {
                    rec.status = AgentRun.ActionStatus.BLOCKED;
                    step(run, AgentRun.Role.REMEDIATION, a.label + ": not allowed", d.reason(), 0);
                }
            }
        }
        if (run.actions.stream().anyMatch(a -> a.status == AgentRun.ActionStatus.FAILED || a.status == AgentRun.ActionStatus.UNVERIFIED)) {
            handOff(run, t, "An action didn't complete or couldn't be verified.");
            return run;
        }
        if (run.actions.stream().anyMatch(a -> a.status == AgentRun.ActionStatus.PENDING_APPROVAL)) {
            run.status = AgentRun.Status.AWAITING_APPROVAL;
            outcome(run, "Waiting for a support person to approve the actions.");
            aiNote(number,
                    "Waiting for approval to run: " + String.join(", ", run.actions.stream()
                            .filter(a -> a.status == AgentRun.ActionStatus.PENDING_APPROVAL).map(a -> a.label).toList())
                            + ".\n\n" + interpretationNote(run, t), "approval");
            comment(t, "I've found what's needed to fix this and asked a member of the support team to approve it. "
                    + "You'll get an update here shortly.", "status");
            save(run);
            return run;
        }
        finish(run, t);
        return run;
    }

    /** A support person approves the actions waiting in the latest run, which then run and finish the ticket. */
    public AgentRun approve(String number, Person by) {
        AgentRun latest = runs.latest(number);
        return latest == null ? doApprove(number, by) : traced(number, latest.id, null, () -> doApprove(number, by));
    }

    private AgentRun doApprove(String number, Person by) {
        AgentRun run = requireOpen(number, AgentRun.Status.AWAITING_APPROVAL);
        tracer().stage("APPROVAL");
        tracer().decision("Approved by " + by.name(), "Running the actions that waited for approval",
                Tracer.map("approver", by.id(), "pending", run.actions.stream()
                        .filter(a -> a.status == AgentRun.ActionStatus.PENDING_APPROVAL).map(a -> a.action).toList()));
        Ticket t = index.get(number);
        AppSettings.Agent cfg = settings.get().agent;
        for (AgentRun.ActionRecord rec : run.actions) {
            if (rec.status == AgentRun.ActionStatus.PENDING_APPROVAL) {
                rec.decidedBy = by.name();
                execute(run, t, rec, Action.byId(rec.action), by.id(), cfg);
            }
        }
        journal.add(number, TicketJournal.Kind.WORK_NOTE, by.id(), by.name(), by.role().name(),
                "Approved: " + String.join(", ", run.actions.stream().filter(a -> by.name().equals(a.decidedBy)).map(a -> a.label).toList()),
                "approval");
        if (run.actions.stream().anyMatch(a -> a.status == AgentRun.ActionStatus.FAILED || a.status == AgentRun.ActionStatus.UNVERIFIED)) {
            handOff(run, t, "An approved action didn't complete or couldn't be verified.", by);
        } else {
            finish(run, t);
        }
        return run;
    }

    /** A support person rejects the actions. The ticket goes to them, with the AI's notes. */
    public AgentRun reject(String number, Person by, String reason) {
        AgentRun latest = runs.latest(number);
        return latest == null ? doReject(number, by, reason) : traced(number, latest.id, null, () -> doReject(number, by, reason));
    }

    private AgentRun doReject(String number, Person by, String reason) {
        AgentRun run = requireOpen(number, AgentRun.Status.AWAITING_APPROVAL);
        tracer().stage("APPROVAL");
        tracer().decision("Rejected by " + by.name(), reason == null || reason.isBlank() ? "No reason given" : reason,
                Tracer.map("reviewer", by.id()));
        for (AgentRun.ActionRecord rec : run.actions) {
            if (rec.status == AgentRun.ActionStatus.PENDING_APPROVAL) {
                rec.status = AgentRun.ActionStatus.REJECTED;
                rec.decidedBy = by.name();
            }
        }
        String why = reason == null || reason.isBlank() ? "no reason given" : reason.trim();
        step(run, AgentRun.Role.RESOLVER, "Actions rejected by " + by.name(), why, 0);
        handOff(run, index.get(number), "Actions rejected by " + by.name() + ": " + why, by);
        return run;
    }

    /** The requester says whether the steps they were given fixed it. */
    public AgentRun confirm(String number, boolean fixed, Person by) {
        AgentRun latest = runs.latest(number);
        return latest == null ? doConfirm(number, fixed, by) : traced(number, latest.id, null, () -> doConfirm(number, fixed, by));
    }

    private AgentRun doConfirm(String number, boolean fixed, Person by) {
        AgentRun run = requireOpen(number, AgentRun.Status.AWAITING_REQUESTER);
        tracer().stage("REQUESTER");
        tracer().decision(fixed ? "Requester confirmed the fix" : "Requester says it isn't fixed", by.name(),
                Tracer.map("fixed", fixed));
        Ticket t = index.get(number);
        if (fixed) {
            step(run, AgentRun.Role.RESOLVER, "Requester confirmed the fix", by.name(), 0);
            tickets.resolveAs(number, resolutionText(run, t), groupOf(t), Directory.AI_ID);
            run.status = AgentRun.Status.RESOLVED;
            run.finishedAt = clock.get();
            outcome(run, "The requester confirmed the steps fixed it.");
            comment(t, "Thanks for confirming. I've resolved the ticket. If the problem comes back, reopen it and a "
                    + "person from the support team will pick it up.", "resolution");
            save(run);
            learn(() -> experience.resolved(number, true));
        } else {
            step(run, AgentRun.Role.RESOLVER, "Requester says it isn't fixed", by.name(), 0);
            learn(() -> experience.notFixed(number));
            handOff(run, t, "The requester says the suggested steps didn't fix it.");
        }
        return run;
    }

    /** The requester replied to a comment. If the AI asked them a question, it tries again with the answer. */
    public boolean replied(String number) {
        AgentRun run = runs.latest(number);
        if (run == null || run.status != AgentRun.Status.AWAITING_REQUESTER || !run.awaitingReply) {
            return false;
        }
        run.awaitingReply = false;
        run.status = AgentRun.Status.CONTINUED;
        run.finishedAt = clock.get();
        step(run, AgentRun.Role.RESOLVER, "Requester replied", "Starting a new pass with their answer.", 0);
        return submit(number, "requester replied");
    }

    /** The requester closed the ticket: a run still waiting on them, or on an approval, stops waiting. */
    public void closedByRequester(String number) {
        AgentRun run = runs.latest(number);
        if (run != null && run.open()) {
            run.status = AgentRun.Status.CLOSED;
            run.awaitingReply = false;
            run.finishedAt = clock.get();
            run.actions.stream().filter(a -> a.status == AgentRun.ActionStatus.PENDING_APPROVAL)
                    .forEach(a -> a.status = AgentRun.ActionStatus.SKIPPED);
            step(run, AgentRun.Role.RESOLVER, "Closed by the requester", "They no longer need help.", 0);
        }
    }

    /** After a reopen, an AI-resolved ticket goes to a person rather than back to the AI. */
    public void reopened(Ticket t, Person by) {
        String runId = UUID.randomUUID().toString();
        traced(t.number(), runId, "reopened by " + by.name(), () -> {
            doReopened(t, by, runId);
            return null;
        });
    }

    private void doReopened(Ticket t, Person by, String runId) {
        tracer().stage("REOPEN");
        tracer().decision("Reopened by " + by.name(), "An AI-resolved ticket that comes back goes to a person", Tracer.map());
        AgentRun run = new AgentRun();
        run.id = runId;
        run.ticket = t.number();
        run.trigger = "reopened by " + by.name();
        run.startedAt = clock.get();
        AgentRun previous = runs.latest(t.number());
        if (previous != null) {
            run.plan = previous.plan;
            run.critique = previous.critique;
            run.triage = previous.triage;
            run.sources = previous.sources;
        }
        handOff(run, t, "Reopened by " + by.name() + " after the AI specialist resolved it, so the fix didn't hold.");
    }

    // ---- Steps of the flow ----

    /**
     * Checks whether the ticket matches a learned playbook and records which path the AI takes. Returns the playbook
     * as a hint for an Assisted or Reflex match, or null for the full pipeline. In shadow mode it always returns null;
     * the evidence shows how often recognition would have been right.
     */
    private Explorer.Hint recognise(AgentRun run, Ticket t) {
        if (experience == null) {
            return null;
        }
        long started = System.currentTimeMillis();
        try {
            com.resolvedesk.experience.Recognition r = experience.recognise(t);
            if (r == null) {
                return null;
            }
            run.recognition = r;
            tracer().stage("RECOGNITION");
            tracer().decision(r.headline(), r.reason(), Tracer.map("recognition", r));
            StringBuilder detail = new StringBuilder(r.reason());
            r.checks().forEach(c -> detail.append(c.ok() ? " ✓ " : " ✗ ").append(c.name()).append(": ").append(c.detail()));
            com.resolvedesk.experience.Playbook pb = r.shadow() || r.path() == com.resolvedesk.experience.Recognition.Path.SLOW
                    ? null : experience.playbook(r.playbookId());
            // Who does each step comes from the sources, since a small model's labels can be wrong; but labels a person
            // set by editing the playbook are trusted, and the plan keeps them.
            Explorer.Hint hint = pb == null || pb.steps.isEmpty() ? null : new Explorer.Hint(pb.title, pb.successes,
                    pb.steps.stream().map(com.resolvedesk.experience.Playbook.Step::text).toList(), List.copyOf(pb.sources),
                    pb.editedBy == null ? null : pb.steps.stream()
                            .map(s -> "USER".equals(s.type()) ? Plan.Type.USER : Plan.Type.AGENT).toList());
            if (r.shadow()) {
                detail.append(" Shadow mode: the full pipeline runs anyway.");
            } else if (hint != null && r.path() == com.resolvedesk.experience.Recognition.Path.REFLEX) {
                detail.append(" Applying it directly: no search, no planning, no critic.");
            } else if (hint != null) {
                detail.append(" Following it: search without rewriting, plan from the playbook, no research loops.");
            }
            step(run, AgentRun.Role.RESOLVER, r.headline(), detail.toString(), System.currentTimeMillis() - started);
            return hint;
        } catch (RuntimeException e) {
            log.warn("Recognition failed on {}", t.number(), e);
            return null;
        }
    }

    /** Recording experience must never break the ticket's own flow. */
    private void learn(Runnable r) {
        if (experience == null) {
            return;
        }
        try {
            r.run();
        } catch (RuntimeException e) {
            log.warn("Couldn't record a lesson", e);
        }
    }

    private void execute(AgentRun run, Ticket t, AgentRun.ActionRecord rec, Action a, String by, AppSettings.Agent cfg) {
        long started = System.currentTimeMillis();
        Remediation.Result res = remediation.run(a, t, by, Duration.ofMinutes(cfg.resetLinkMinutes));
        String stageBefore = tracer().stage();
        tracer().stage("REMEDIATION");
        tracer().action(a.label + (res.ok() ? res.verified() ? ": done and verified" : ": done, not verified" : ": failed"),
                res.detail(), System.currentTimeMillis() - started, Tracer.map("action", a.id, "target", t.requesterId(),
                        "by", by, "ok", res.ok(), "detail", res.detail(), "verified", res.verified(),
                        "verification", res.verification()));
        tracer().stage(stageBefore);
        rec.detail = res.detail();
        rec.verification = res.verification();
        rec.status = !res.ok() ? AgentRun.ActionStatus.FAILED
                : res.verified() ? AgentRun.ActionStatus.VERIFIED : AgentRun.ActionStatus.UNVERIFIED;
        rec.at = clock.get();
        step(run, AgentRun.Role.REMEDIATION, a.label + (res.ok() ? res.verified() ? ": done and verified" : ": done, not verified" : ": failed"),
                res.detail() + (res.verification() == null ? "" : " " + res.verification()), System.currentTimeMillis() - started);
    }

    /** No actions pending: resolve if something was fixed, otherwise give the requester the steps. */
    private void finish(AgentRun run, Ticket t) {
        Plan plan = run.plan;
        boolean acted = run.actions.stream().anyMatch(a -> a.status == AgentRun.ActionStatus.VERIFIED);
        List<Plan.Step> agentSteps = plan.of(Plan.Type.AGENT);
        List<Plan.Step> userSteps = plan.of(Plan.Type.USER);
        int score = run.critique == null ? 0 : run.critique.score();
        // Staff-only steps send the ticket to a person, unless the requester has their own steps from a confident
        // plan to try first; the staff steps then wait in a work note.
        if (!acted && !agentSteps.isEmpty() && (userSteps.isEmpty() || score < settings.get().agent.autoMinScore)) {
            handOff(run, t, "The plan needs steps only support staff can do.");
            return;
        }
        if (acted) {
            tickets.resolveAs(t.number(), resolutionText(run, t), groupOf(t), Directory.AI_ID);
            run.status = AgentRun.Status.RESOLVED;
            run.finishedAt = clock.get();
            comment(t, reply(run, t, true), "resolution");
            if (!agentSteps.isEmpty()) {
                aiNote(t.number(),
                        "Resolved automatically. If the requester reopens it, the plan also had these staff steps:\n"
                                + numbered(agentSteps), "followup");
            }
            step(run, AgentRun.Role.RESOLVER, "Resolved the ticket", "The requester can reopen it if the problem returns.", 0);
            outcome(run, "Verified actions fixed it, so the ticket is resolved.");
            save(run);
            learn(() -> experience.resolved(t.number(), false));
        } else {
            run.status = AgentRun.Status.AWAITING_REQUESTER;
            comment(t, reply(run, t, false), "steps");
            if (!agentSteps.isEmpty()) {
                aiNote(t.number(),
                        "Sent the requester their steps. If they still need help, the plan also had these staff steps:\n"
                                + numbered(agentSteps), "followup");
            }
            step(run, AgentRun.Role.RESOLVER, "Sent steps to the requester", "Waiting for them to confirm the fix.", 0);
            outcome(run, "Steps sent to the requester, waiting for them to confirm.");
        }
        save(run);
    }

    private void ask(AgentRun run, Ticket t, String question) {
        run.status = AgentRun.Status.AWAITING_REQUESTER;
        run.awaitingReply = true;
        Person requester = directory.get(t.requesterId());
        comment(t, (requester == null ? "" : "Hi " + requester.firstName() + ", ") + "I need one detail to find the right fix: "
                + forRequester(question, t, requester) + "\n\nReply here and I'll pick it up again.", "question");
        step(run, AgentRun.Role.RESOLVER, "Asked the requester a question", question, 0);
        outcome(run, "Asked: " + question);
        save(run);
    }

    private void handOff(AgentRun run, Ticket t, String reason) {
        handOff(run, t, reason, null);
    }

    /** Assigns the ticket to a person and leaves them the AI's interpretation as a work note. */
    private void handOff(AgentRun run, Ticket t, String reason, Person to) {
        String group;
        Person assignee;
        group = groupOf(t);
        if (to != null) {
            assignee = to;
        } else {
            assignee = leastBusy(group);
            if (assignee == null) {
                // Nobody in the group: the service desk catches it.
                group = "Service Desk";
                assignee = leastBusy(group);
            }
        }
        tickets.assign(t.number(), Ticket.State.IN_PROGRESS, group, assignee == null ? null : assignee.id());
        run.handoff = new AgentRun.Handoff(group, assignee == null ? null : assignee.id(),
                assignee == null ? null : assignee.name(), reason);
        run.status = AgentRun.Status.HANDED_OFF;
        run.finishedAt = clock.get();
        aiNote(t.number(),
                "Handed off to " + (assignee == null ? group + " (nobody available)" : assignee.name() + " in " + group) + ".\nReason: " + reason
                        + "\n\n" + interpretationNote(run, t), "handoff");
        comment(t, "I've passed your ticket to the " + group + " team" + (assignee == null ? "" : ", where "
                + assignee.firstName() + " will pick it up") + ". They can see everything I tried, so you won't need to "
                + "explain it again.", "handoff");
        step(run, AgentRun.Role.RESOLVER, "Handed off to " + (assignee == null ? group : assignee.name() + " (" + group + ")"),
                reason, 0);
        outcome(run, reason);
        save(run);
    }

    /** The work note a person reads when they take over: what the AI thinks is wrong and how sure it is. */
    private String interpretationNote(AgentRun run, Ticket t) {
        StringBuilder b = new StringBuilder();
        Plan plan = run.plan;
        Critique c = run.critique;
        b.append("Problem interpretation: ").append(plan == null || plan.interpretation().isBlank()
                ? t.shortDescription() : plan.interpretation()).append('\n');
        if (t.subCategory() != null) {
            b.append("Triage: ").append(t.category()).append(" › ").append(t.subCategory())
                    .append(t.priority() == null ? "" : " · " + t.priority() + " " + t.priority().label).append('\n');
        }
        if (c != null) {
            b.append("Critic: ").append(c.score()).append("/5 (evidence allows up to ").append(c.evidenceCap())
                    .append(c.llmScore() == null ? "" : ", model said " + c.llmScore()).append(")\n");
            for (Critique.Signal s : c.signals()) {
                if (!s.ok()) {
                    b.append("  - ").append(s.name()).append(": ").append(s.detail()).append('\n');
                }
            }
            for (String issue : c.issues()) {
                b.append("  - ").append(issue).append('\n');
            }
        }
        if (!run.actions.isEmpty()) {
            b.append("Actions:\n");
            for (AgentRun.ActionRecord a : run.actions) {
                b.append("  - ").append(a.label).append(": ").append(a.status.name().toLowerCase(Locale.ROOT).replace('_', ' '))
                        .append(a.reason == null ? "" : " (" + a.reason + ")").append('\n');
            }
        }
        if (plan != null && !plan.steps().isEmpty()) {
            b.append("Suggested plan (not verified by a person):\n").append(numbered(plan.steps()));
        }
        if (run.sources != null) {
            List<String> all = new ArrayList<>(run.sources.articles());
            all.addAll(run.sources.incidents());
            if (!all.isEmpty()) {
                b.append("Sources: ").append(String.join(", ", all)).append('\n');
            }
        }
        return b.toString().trim();
    }

    /** The comment the requester reads. Written from the run, not by the model, so it states only what happened. */
    private String reply(AgentRun run, Ticket t, boolean resolved) {
        Person requester = directory.get(t.requesterId());
        StringBuilder b = new StringBuilder();
        // The greeting is its own line, so a summary like "Uninstall AnyConnect, install GlobalProtect…" reads as a
        // sentence rather than being spliced into "Hi Nina, …".
        b.append("Hi ").append(requester == null ? "there" : requester.firstName()).append(",\n\n");
        String summary = run.plan.summary() == null ? "" : run.plan.summary().trim();
        // The model sometimes writes the summary for staff ("the requester…"); then a plain opener reads better.
        if (summary.isEmpty() || summary.toLowerCase(Locale.ROOT).contains("requester")) {
            summary = resolved ? "Here's what I did about your ticket." : "Here are the documented steps for this problem.";
        }
        summary = Character.toUpperCase(summary.charAt(0)) + summary.substring(1);
        if (!summary.matches("(?s).*[.!?]$")) {
            summary += ".";
        }
        b.append(forRequester(summary, t, requester));
        b.append("\n\n");
        List<AgentRun.ActionRecord> done = run.actions.stream().filter(a -> a.status == AgentRun.ActionStatus.VERIFIED).toList();
        if (!done.isEmpty()) {
            b.append("What I did:\n");
            for (AgentRun.ActionRecord a : done) {
                Action action = Action.byId(a.action);
                b.append("- ").append(action == null ? a.detail : action.toRequester()
                        .replace("{email}", requester == null ? "your work email" : requester.email())
                        .replace("{minutes}", String.valueOf(settings.get().agent.resetLinkMinutes))).append('\n');
            }
            b.append('\n');
        }
        List<AgentRun.ActionRecord> skipped = run.actions.stream().filter(a -> a.status == AgentRun.ActionStatus.SKIPPED).toList();
        for (AgentRun.ActionRecord a : skipped) {
            b.append("Note: ").append(a.reason).append("\n\n");
        }
        List<Plan.Step> user = run.plan.of(Plan.Type.USER);
        if (!user.isEmpty()) {
            b.append(resolved ? "What you need to do:\n" : "Try these steps:\n").append(forRequester(numbered(user), t, requester)).append('\n');
        }
        b.append(resolved ? "If this didn't fix it, reopen the ticket and a person will pick it up."
                : "Let me know below whether this fixed it.");
        return b.toString().trim();
    }

    /** What goes in the ticket's resolution field, which later tickets search as a past incident. */
    private String resolutionText(AgentRun run, Ticket t) {
        StringBuilder b = new StringBuilder("Resolved by the AI specialist. ");
        if (run.plan.interpretation() != null && !run.plan.interpretation().isBlank()) {
            b.append(run.plan.interpretation().trim()).append(' ');
        }
        int i = 1;
        for (AgentRun.ActionRecord a : run.actions) {
            Action action = Action.byId(a.action);
            if (a.status == AgentRun.ActionStatus.VERIFIED && action != null) {
                b.append(i++).append(". ").append(action.done()).append(' ');
            }
        }
        for (Plan.Step s : run.plan.of(Plan.Type.USER)) {
            b.append(i++).append(". ").append(s.text().trim()).append(' ');
        }
        return b.toString().trim();
    }

    /** A work note from the AI: staff only, and traced. */
    private void aiNote(String number, String text, String tag) {
        journal.add(number, TicketJournal.Kind.WORK_NOTE, Directory.AI_ID, directory.ai().name(), "AI", text, tag);
        tracer().action("Work note (" + tag + ")", text.length() > 120 ? text.substring(0, 120) + "…" : text, 0,
                Tracer.map("tag", tag, "text", text));
    }

    private void outcome(AgentRun run, String reason) {
        tracer().stage("OUTCOME");
        tracer().decision("Outcome: " + run.status, reason, Tracer.map("status", run.status, "handoff", run.handoff,
                "actions", run.actions.stream().map(a -> Tracer.map("action", a.action, "status", a.status)).toList()));
    }

    private void comment(Ticket t, String text, String tag) {
        tracer().stage("OUTCOME");
        tracer().action("Comment to requester (" + tag + ")", text.length() > 120 ? text.substring(0, 120) + "…" : text, 0,
                Tracer.map("tag", tag, "text", text, "emailed", t.requesterId()));
        journal.add(t.number(), TicketJournal.Kind.COMMENT, Directory.AI_ID, directory.ai().name(), "AI", text, tag);
        if (t.requesterId() != null && directory.get(t.requesterId()) != null) {
            directory.send(t.requesterId(), "Update on " + t.number() + ": " + t.shortDescription(), text, t.number());
        }
    }

    /**
     * The critic's search suggestions, or its gaps as queries when it gave none, minus anything already searched.
     */
    static List<String> researchQueries(Critique c, List<String> done) {
        List<String> out = new ArrayList<>();
        List<String> candidates = new ArrayList<>(c.searchFor());
        if (candidates.isEmpty()) {
            c.gaps().forEach(g -> candidates.add(g.length() > 120 ? g.substring(0, 120) : g));
        }
        for (String q : candidates) {
            String v = q.trim();
            if (!v.isEmpty() && done.stream().noneMatch(v::equalsIgnoreCase) && out.stream().noneMatch(v::equalsIgnoreCase)
                    && out.size() < 3) {
                out.add(v);
            }
        }
        return out;
    }

    private static AgentRun.Sources sources(ResolutionService.Prepared p) {
        IncidentSearchResult r = p.result();
        return new AgentRun.Sources(p.usedArticles(), p.usedIncidents(),
                r.knowledge().covered() ? r.knowledge().bestArticle() : null, r.totalMillis());
    }

    /** The ticket's support group, or where triage routes it. */
    private static String groupOf(Ticket t) {
        return t.assignmentGroup() != null ? t.assignmentGroup() : Routing.group(t.category(), t.subCategory());
    }

    private Person leastBusy(String group) {
        return directory.members(group).stream()
                .min(Comparator.comparingLong((Person p) -> index.count(new IncidentIndex.Filter(null, Ticket.State.IN_PROGRESS, null, p.id())))
                        .thenComparing(Person::id))
                .orElse(null);
    }

    private long questionsAsked(String number) {
        return journal.list(number, false).stream()
                .filter(e -> Directory.AI_ID.equals(e.authorId()) && "question".equals(e.tag())).count();
    }

    /** Comments so far, oldest first, for the explorer. */
    private String conversation(String number) {
        StringBuilder b = new StringBuilder();
        for (TicketJournal.Entry e : journal.list(number, false)) {
            if ("question".equals(e.tag()) || !Directory.AI_ID.equals(e.authorId())) {
                b.append(Directory.AI_ID.equals(e.authorId()) ? "AI specialist: " : "Requester: ").append(e.text()).append('\n');
                // The end of an attached log is where the error usually is, so the explorer sees it as context.
                for (var a : e.attachments() == null ? List.<com.resolvedesk.incident.TicketAttachments.Attachment>of() : e.attachments()) {
                    var stored = attachments == null ? null : attachments.get(number, a.id());
                    String tail = stored == null ? null : attachments.textTail(stored, 1500);
                    b.append("  [attached ").append(a.name()).append(tail == null ? "]" : ", last lines:\n" + tail + "\n  ]").append('\n');
                }
            }
        }
        return b.toString().trim();
    }

    /** The requester's own comments, which can add search terms the first description lacked. */
    private String requesterReplies(String number) {
        StringBuilder b = new StringBuilder();
        for (TicketJournal.Entry e : journal.list(number, false)) {
            if ("EMPLOYEE".equals(e.authorRole())) {
                b.append(e.text()).append('\n');
            }
        }
        return b.toString().trim();
    }

    private AgentRun requireOpen(String number, AgentRun.Status status) {
        AgentRun run = runs.latest(number);
        if (run == null || run.status != status) {
            throw new IllegalArgumentException("The AI specialist isn't waiting on that for " + number + ".");
        }
        return run;
    }

    private void step(AgentRun run, AgentRun.Role role, String title, String detail, long millis) {
        run.steps.add(new AgentRun.Step(role, title, detail, clock.get(), millis));
        save(run);
    }

    private void save(AgentRun run) {
        run.updatedAt = clock.get();
        Tracer tr = current.get();
        if (tr != null) {
            run.modelCalls = Math.max(run.modelCalls, tr.calls() - run.spotCheckCalls);
        }
        runs.save(run);
    }

    static String describe(Plan plan) {
        if (plan.steps().isEmpty()) {
            return plan.hasQuestion() ? "Needs more detail: " + plan.question()
                    : "No plan: " + (plan.interpretation().isBlank() ? "the sources don't fit" : plan.interpretation());
        }
        long actions = plan.of(Plan.Type.ACTION).size();
        return (plan.interpretation().isBlank() ? "" : plan.interpretation() + " ")
                + plan.steps().size() + " steps" + (actions == 0 ? "" : ", " + actions + " automated")
                + ("fallback".equals(plan.source()) ? " (model unavailable, built from the best article)" : "");
    }

    static String describe(Critique c) {
        List<String> parts = new ArrayList<>();
        parts.add("Evidence allows up to " + c.evidenceCap() + (c.llmScore() == null ? "" : ", model said " + c.llmScore()));
        for (Critique.Signal s : c.signals()) {
            parts.add((s.ok() ? "✓ " : "✗ ") + s.detail());
        }
        c.issues().forEach(i -> parts.add("Issue: " + i));
        return String.join(" · ", parts);
    }

    /**
     * Model-written text going to the requester. The model only saw masked past incidents, but it can still invent
     * or echo someone's details; the requester's own name, email and whatever they wrote in the ticket are kept.
     */
    private String forRequester(String text, Ticket t, Person requester) {
        List<String> own = requester == null ? List.of() : List.of(requester.name(), requester.email(), requester.firstName());
        String ticketText = t.shortDescription() + "\n" + (t.description() == null ? "" : t.description());
        return resolution.search().maskExcept(text, ticketText, own);
    }

    private static String numbered(List<Plan.Step> steps) {
        StringBuilder b = new StringBuilder();
        int i = 1;
        for (Plan.Step s : steps) {
            b.append(i++).append(". ").append(s.text().trim()).append('\n');
        }
        return b.toString();
    }
}
