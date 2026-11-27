package com.resolvedesk.experience;

import com.resolvedesk.agent.Action;
import com.resolvedesk.agent.AgentRun;
import com.resolvedesk.agent.AgentRunStore;
import com.resolvedesk.agent.Plan;
import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.incident.ChangeEvent;
import com.resolvedesk.incident.ChangeService;
import com.resolvedesk.incident.IncidentIndex;
import com.resolvedesk.incident.Ticket;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.org.Directory;
import com.resolvedesk.privacy.PiiRedactor;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The AI specialist's experience. Every resolved ticket becomes a lesson with a verdict (confirmed, held, reopened),
 * and consolidation condenses lessons about the same problem into playbooks that earn trust from their record.
 * Recognition matches a new ticket against those playbooks using the embedding already stored for it, so it costs
 * no model call.
 *
 * <p>Restricted tickets never become lessons, and lesson text is PII-masked when recorded, so a playbook can't carry
 * one person's case into another's answer. State lives in {@code experience.json} in the data folder.
 */
@Service
public class ExperienceService {
    private static final Logger log = LoggerFactory.getLogger(ExperienceService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_SHADOW = 5000;
    private static final Set<String> STOP = Set.of("the", "and", "for", "with", "not", "but", "can", "cannot", "can't",
            "from", "this", "that", "have", "has", "had", "are", "was", "were", "been", "being", "will", "would", "could",
            "should", "into", "out", "after", "before", "when", "what", "how", "why", "who", "our", "your", "you", "they",
            "them", "their", "there", "here", "its", "it's", "too", "very", "any", "all", "one", "two", "new", "get", "got",
            "need", "needs", "help", "please", "now", "still", "just", "also", "doesn't", "don't", "won't", "isn't", "keeps",
            "my", "me", "is", "it", "to", "of", "on", "in", "at", "an", "a", "or", "be", "do", "does", "did", "i", "we", "so",
            "since", "today", "yesterday", "morning", "working", "work", "issue", "problem", "trying", "tried", "user",
            "customer", "employee", "person", "placeholder");

    /** Everything kept between restarts. */
    public static class State {
        public List<Lesson> lessons = new ArrayList<>();
        public List<Playbook> playbooks = new ArrayList<>();
        /** The latest recognition per ticket, made before the ticket was resolved. */
        public Map<String, Recognition> shadow = new LinkedHashMap<>();
        /** Runs that acted on a playbook, per ticket. */
        public Map<String, Use> uses = new LinkedHashMap<>();
        /** Reflex runs checked against the full pipeline, per ticket. */
        public Map<String, SpotCheck> spotChecks = new LinkedHashMap<>();
        public int nextNumber = 1;
        public int sinceConsolidation;
        public Consolidation lastRun;
    }

    /** What one consolidation did. */
    public record Consolidation(Instant at, long millis, int lessons, int counted, int outdated, int playbooks,
                                int created, int updated, int suspended, int distilled, String error) {}

    public record Stats(int lessons, int pending, int confirmed, int held, int reopened, int byAi, int byStaff,
                        int learnedFromColleagues, int fromHistory, int outdated, int playbooks, int learning, int assisted,
                        int reflex, int readyForReflex, int suspended, int retired) {}

    /**
     * Shadow mode: how often the AI would have used a playbook, and how often the fix that worked agreed.
     *
     * @param judged   would-use recognitions whose ticket now has a verdict
     * @param agreed   of those, the fix that worked belongs to the recognised playbook
     */
    public record Shadow(int recognitions, int wouldUse, int wouldReflex, int judged, int agreed, Double agreement) {}

    /**
     * A run that acted on a playbook.
     *
     * @param fellBack the plan it guided scored too low, so the run researched as usual without it
     */
    public record Use(String playbookId, String title, Recognition.Path path, boolean fellBack, int score, Instant at) {}

    /**
     * Runs that acted on a playbook and how they turned out.
     *
     * @param judged    uses whose ticket now has a verdict
     * @param succeeded of those, the fix held or was confirmed
     */
    public record Acted(int runs, int fellBack, int judged, int succeeded, Double successRate) {}

    /**
     * A Reflex run compared with what the full pipeline would have done.
     *
     * @param inconclusive the full pipeline found no confident plan, so there was nothing to compare
     */
    public record SpotCheck(String playbookId, boolean agreed, boolean inconclusive, String detail, Instant at) {}

    public record Spot(int checked, int agreed, int disagreed, int inconclusive) {}

    public record Overview(Stats stats, Shadow shadow, Acted acted, Spot spot, List<Playbook> playbooks, Consolidation lastRun,
                           boolean consolidating, AppSettings.Playbooks settings) {}

    public record Detail(Playbook playbook, List<Lesson> lessons, List<Map.Entry<String, Recognition>> recognitions) {}

    private final SettingsService settings;
    private final IncidentIndex index;
    private final AgentRunStore runs;
    private final PiiRedactor redactor;
    private final ChangeService changes;
    private final Distiller distiller;
    private final Path file;
    private final State state;
    private final AtomicBoolean consolidating = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "experience");
        t.setDaemon(true);
        return t;
    });
    private Supplier<Instant> clock = Instant::now;

    @Autowired
    public ExperienceService(SettingsService settings, IncidentIndex index, AgentRunStore runs, PiiRedactor redactor,
                             ChangeService changes, OllamaClient ollama) {
        this.settings = settings;
        this.index = index;
        this.runs = runs;
        this.redactor = redactor;
        this.changes = changes;
        this.distiller = new Distiller(ollama);
        this.file = settings.dataDir().resolve("experience.json");
        this.state = load();
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    /** For tests. */
    public void setClock(Supplier<Instant> clock) {
        this.clock = clock;
    }

    private AppSettings.Playbooks cfg() {
        return settings.get().playbooks;
    }

    // ---- Recording lessons ----

    /**
     * A ticket was resolved, by the AI or by a person.
     *
     * @param confirmed the requester confirmed the AI's steps fixed it
     */
    public void resolved(String number, boolean confirmed) {
        if (!cfg().enabled) {
            return;
        }
        Ticket t = index.get(number);
        if (t == null || !t.state().done() || t.access().restricted()) {
            return;
        }
        AgentRun run = runs.latest(number);
        Lesson l = lesson(t, run);
        l.verdict = confirmed ? Lesson.Verdict.CONFIRMED : Lesson.Verdict.PENDING;
        l.verdictAt = confirmed ? clock.get() : null;
        add(l);
    }

    /** The requester says the AI's steps didn't fix it: a failed lesson, though the ticket stays open. */
    public void notFixed(String number) {
        if (!cfg().enabled) {
            return;
        }
        Ticket t = index.get(number);
        AgentRun run = runs.latest(number);
        if (t == null || t.access().restricted() || run == null || run.plan == null) {
            return;
        }
        Lesson l = lesson(t, run);
        l.resolvedAt = clock.get();
        l.verdict = Lesson.Verdict.REOPENED;
        l.verdictAt = clock.get();
        add(l);
    }

    /** The fix didn't hold. */
    public synchronized void reopened(String number) {
        Lesson latest = null;
        for (Lesson l : state.lessons) {
            if (l.ticket.equals(number) && l.verdict != Lesson.Verdict.REOPENED
                    && (latest == null || after(l.resolvedAt, latest.resolvedAt))) {
                latest = l;
            }
        }
        if (latest != null) {
            latest.verdict = Lesson.Verdict.REOPENED;
            latest.verdictAt = clock.get();
            save();
        }
    }

    /**
     * Imports tickets resolved before experience was recorded, as lessons from staff. Fixes older than the hold
     * window count as held. Returns how many were added.
     */
    public int learnFromHistory() {
        Set<String> known;
        synchronized (this) {
            known = state.lessons.stream().map(l -> l.ticket).collect(Collectors.toSet());
        }
        Instant held = clock.get().minus(Duration.ofDays(cfg().holdDays));
        List<Lesson> added = new ArrayList<>();
        for (Ticket t : index.all()) {
            if (!t.searchable() || t.access().restricted() || known.contains(t.number())) {
                continue;
            }
            Lesson l = lesson(t, null);
            l.fromHistory = true;
            l.by = Directory.AI_ID.equals(t.assignedTo()) ? Lesson.By.AI : Lesson.By.STAFF;
            l.verdict = t.resolvedAt().isBefore(held) ? Lesson.Verdict.HELD : Lesson.Verdict.PENDING;
            l.verdictAt = l.verdict == Lesson.Verdict.HELD ? clock.get() : null;
            added.add(l);
        }
        synchronized (this) {
            for (Lesson l : added) {
                l.id = nextLessonId(l.ticket);
                state.lessons.add(l);
            }
            state.sinceConsolidation += added.size();
            save();
        }
        return added.size();
    }

    private Lesson lesson(Ticket t, AgentRun run) {
        AppSettings.Privacy privacy = settings.get().privacy;
        Lesson l = new Lesson();
        l.ticket = t.number();
        l.category = t.category().name();
        l.subCategory = t.subCategory();
        l.product = t.product();
        l.location = t.location();
        l.requesterId = t.requesterId();
        l.problem = redactor.redact(t.problemText(), privacy);
        l.resolution = t.resolution() == null ? null : redactor.redact(t.resolution(), privacy);
        l.resolvedAt = t.resolvedAt() != null ? t.resolvedAt() : clock.get();
        l.by = Directory.AI_ID.equals(t.assignedTo()) ? Lesson.By.AI : Lesson.By.STAFF;
        if (run != null && run.status == AgentRun.Status.HANDED_OFF && l.by == Lesson.By.STAFF) {
            l.afterHandoff = true;
        }
        if (run != null && run.plan != null && (l.by == Lesson.By.AI || t.resolution() == null)) {
            for (AgentRun.ActionRecord a : run.actions) {
                Action action = Action.byId(a.action);
                if (a.status == AgentRun.ActionStatus.VERIFIED && action != null) {
                    l.steps.add(new Playbook.Step("STAFF", action.done()));
                    l.actions.add(action.id);
                }
            }
            for (Plan.Step s : run.plan.steps()) {
                if (s.type() != Plan.Type.ACTION && s.text() != null) {
                    l.steps.add(new Playbook.Step(s.type() == Plan.Type.USER ? "USER" : "STAFF", redactor.redact(s.text(), privacy)));
                }
            }
        }
        if (run != null && run.sources != null) {
            l.sources.addAll(run.sources.articles());
            l.sources.addAll(run.sources.incidents());
        }
        l.vector = index.vector(t.number());
        return l;
    }

    private void add(Lesson l) {
        boolean kick;
        synchronized (this) {
            l.id = nextLessonId(l.ticket);
            Recognition r = state.shadow.get(l.ticket);
            if (r != null) {
                l.recognised = r.playbookId();
                l.recognisedPath = r.path();
            }
            Use u = state.uses.get(l.ticket);
            if (u != null) {
                l.usedPlaybook = u.playbookId();
                l.fellBack = u.fellBack();
            }
            state.lessons.add(l);
            state.sinceConsolidation++;
            kick = state.sinceConsolidation >= cfg().consolidateEvery;
            save();
        }
        if (kick) {
            consolidateAsync();
        }
    }

    private String nextLessonId(String ticket) {
        return ticket + "-" + (state.lessons.stream().filter(x -> x.ticket.equals(ticket)).count() + 1);
    }

    /** Fixes past the hold window that nobody reopened count as held. */
    private synchronized boolean refreshVerdicts() {
        Instant cutoff = clock.get().minus(Duration.ofDays(cfg().holdDays));
        boolean changed = false;
        for (Lesson l : state.lessons) {
            if (l.verdict == Lesson.Verdict.PENDING && l.resolvedAt != null && !l.resolvedAt.isAfter(cutoff)) {
                l.verdict = Lesson.Verdict.HELD;
                l.verdictAt = clock.get();
                changed = true;
            }
        }
        if (changed) {
            save();
        }
        return changed;
    }

    // ---- Recognition ----

    /**
     * Matches the ticket against the playbooks of its category, runs the gut-checks, and says which path the AI
     * would take. Recorded as shadow evidence. Returns null when experience is off or the ticket has no embedding.
     */
    public Recognition recognise(Ticket t) {
        AppSettings.Playbooks cfg = cfg();
        if (!cfg.enabled) {
            return null;
        }
        float[] v = index.vector(t.number());
        if (v == null) {
            return null;
        }
        List<Playbook> candidates;
        List<Lesson> reopenedByRequester;
        synchronized (this) {
            candidates = state.playbooks.stream()
                    .filter(p -> p.status == Playbook.Status.ACTIVE && p.category.equals(t.category().name()))
                    .filter(p -> p.centroid != null && p.centroid.length == v.length).toList();
            reopenedByRequester = t.requesterId() == null ? List.of() : state.lessons.stream()
                    .filter(l -> l.verdict == Lesson.Verdict.REOPENED && t.requesterId().equals(l.requesterId)).toList();
        }
        Map<Playbook, Double> sims = new HashMap<>();
        candidates.forEach(p -> sims.put(p, cosine(v, p.centroid)));
        List<Playbook> ranked = candidates.stream().sorted(Comparator.comparing(sims::get).reversed()).toList();
        Recognition r = decide(t, ranked, sims, reopenedByRequester, cfg);
        synchronized (this) {
            state.shadow.remove(t.number());
            state.shadow.put(t.number(), r);
            while (state.shadow.size() > MAX_SHADOW) {
                state.shadow.remove(state.shadow.keySet().iterator().next());
            }
            save();
        }
        return r;
    }

    private Recognition decide(Ticket t, List<Playbook> ranked, Map<Playbook, Double> sims, List<Lesson> reopened,
                               AppSettings.Playbooks cfg) {
        Instant now = clock.get();
        if (ranked.isEmpty() || sims.get(ranked.get(0)) < cfg.similarity) {
            String closest = ranked.isEmpty() ? "No playbooks for " + t.category() + " yet."
                    : String.format(Locale.ROOT, "The closest, \"%s\", is %.2f similar; %.2f is needed.",
                    ranked.get(0).title, sims.get(ranked.get(0)), cfg.similarity);
            return new Recognition(null, null, null, ranked.isEmpty() ? 0 : sims.get(ranked.get(0)), 0, null, List.of(),
                    Recognition.Path.SLOW, closest, !cfg.act, now);
        }
        Playbook best = ranked.get(0);
        double sim = sims.get(best);
        Playbook second = ranked.size() > 1 ? ranked.get(1) : null;
        double margin = second == null ? 1 : sim - sims.get(second);
        List<Recognition.Check> checks = new ArrayList<>();
        double inside = Math.max(cfg.similarity, best.radius - 0.15);
        checks.add(new Recognition.Check("Familiar", sim >= inside, String.format(Locale.ROOT,
                "%.2f similar; its own cases are at least %.2f.", sim, best.radius)));
        checks.add(new Recognition.Check("Clear match", margin >= cfg.margin, second == null ? "No other playbook is close."
                : String.format(Locale.ROOT, "%.2f ahead of \"%s\"; %.2f needed.", margin, second.title, cfg.margin)));
        Set<String> words = terms(t.problemText());
        List<String> pointing = best.neighbour == null ? List.of()
                : best.neighbour.terms().stream().filter(words::contains).toList();
        checks.add(new Recognition.Check("Nothing unusual", pointing.isEmpty(), pointing.isEmpty()
                ? "No words that point to a neighbouring playbook."
                : "Mentions " + String.join(", ", pointing.stream().map(w -> "\"" + w + "\"").toList())
                + ", which point to \"" + best.neighbour.title() + "\"."));
        boolean again = reopened.stream().anyMatch(l -> best.id.equals(l.playbookId) || best.id.equals(l.recognised));
        checks.add(new Recognition.Check("First time for this requester", !again, again
                ? "This requester already reopened a ticket this playbook solved." : "No earlier failure for this requester."));
        boolean ok = checks.stream().allMatch(Recognition.Check::ok);
        Recognition.Path path;
        String reason;
        if (best.level == Playbook.Level.LEARNING) {
            path = Recognition.Path.SLOW;
            reason = "The playbook is still learning: " + best.levelReason;
        } else if (!ok) {
            path = Recognition.Path.SLOW;
            reason = "A gut-check failed: " + checks.stream().filter(c -> !c.ok()).map(Recognition.Check::name)
                    .collect(Collectors.joining(", ")) + ".";
        } else {
            path = best.level == Playbook.Level.REFLEX ? Recognition.Path.REFLEX : Recognition.Path.ASSISTED;
            reason = path == Recognition.Path.REFLEX ? "Trusted playbook and every gut-check passed: no search needed."
                    : "Trusted enough to guide the search: no query rewriting or research loops.";
        }
        return new Recognition(best.id, best.title, best.level, round(sim), round(margin), second == null ? null : second.title,
                checks, path, reason, !cfg.act, now);
    }

    // ---- Consolidation ----

    public boolean consolidating() {
        return consolidating.get();
    }

    /** Starts a consolidation in the background. False when one is already running. */
    public boolean consolidateAsync() {
        if (!consolidating.compareAndSet(false, true)) {
            return false;
        }
        worker.submit(() -> {
            try {
                doConsolidate();
            } catch (RuntimeException e) {
                log.warn("Playbook consolidation failed", e);
            } finally {
                consolidating.set(false);
            }
        });
        return true;
    }

    /** Runs synchronously, for tests and tools. */
    public Consolidation consolidate() {
        while (!consolidating.compareAndSet(false, true)) {
            Thread.onSpinWait();
        }
        try {
            return doConsolidate();
        } finally {
            consolidating.set(false);
        }
    }

    private Consolidation doConsolidate() {
        long started = System.currentTimeMillis();
        AppSettings.Playbooks cfg = cfg();
        refreshVerdicts();
        List<Lesson> lessons;
        List<Playbook> before;
        synchronized (this) {
            lessons = copy(state.lessons, Lesson.class);
            before = copy(state.playbooks, Playbook.class);
            state.sinceConsolidation = 0;
        }
        Instant now = clock.get();
        // Lessons from before a change that applies to them teach nothing about today.
        List<ChangeEvent> all = changes.all();
        for (Lesson l : lessons) {
            ChangeEvent c = all.stream().filter(e -> e.outdates(l.resolvedAt, l.product, l.location,
                    l.problem + "\n" + Objects.toString(l.resolution, ""))).findFirst().orElse(null);
            l.outdatedBy = c == null ? null : c.title();
            float[] fresh = index.vector(l.ticket);
            if (fresh != null) {
                l.vector = fresh;
            }
            l.playbookId = null;
        }
        Set<String> outdatedIds = lessons.stream().filter(l -> l.outdatedBy != null).map(l -> l.id).collect(Collectors.toSet());
        List<Lesson> pool = lessons.stream().filter(l -> l.counted() && l.outdatedBy == null && l.vector != null).toList();

        Map<String, Playbook> byId = new LinkedHashMap<>();
        before.forEach(p -> byId.put(p.id, p));
        int created = 0, updated = 0, suspended = 0;
        List<Playbook> toDistill = new ArrayList<>();
        Map<String, Lesson> lessonById = new HashMap<>();
        lessons.forEach(l -> lessonById.put(l.id, l));

        for (String category : pool.stream().map(l -> l.category).distinct().sorted().toList()) {
            List<Lesson> members = pool.stream().filter(l -> l.category.equals(category))
                    .sorted(Comparator.comparing(l -> l.resolvedAt)).toList();
            List<Group> groups = new ArrayList<>();
            for (Playbook p : before) {
                if (p.category.equals(category) && p.centroid != null) {
                    groups.add(new Group(p.id, p.centroid));
                }
            }
            cluster(members, groups, cfg.similarity);
            for (Group g : groups) {
                long successes = g.members.stream().filter(l -> l.verdict.success()).count();
                Playbook p = g.id == null ? null : byId.get(g.id);
                if (p == null) {
                    if (successes < cfg.minLessons) {
                        continue;
                    }
                    p = new Playbook();
                    synchronized (this) {
                        p.id = String.format(Locale.ROOT, "PB%04d", state.nextNumber++);
                    }
                    p.category = category;
                    p.createdAt = now;
                    byId.put(p.id, p);
                    created++;
                } else if (g.members.isEmpty()) {
                    continue;
                } else {
                    updated++;
                }
                fill(p, g, cfg, now);
                for (Lesson l : g.members) {
                    lessonById.get(l.id).playbookId = p.id;
                }
                if (p.status == Playbook.Status.SUSPENDED && successes >= cfg.minLessons) {
                    p.status = Playbook.Status.ACTIVE;
                    p.statusReason = "Relearned from " + successes + " fixes after the change.";
                }
                Set<String> from = g.members.stream().filter(l -> l.verdict.success()).map(l -> l.id).collect(Collectors.toSet());
                if (p.status == Playbook.Status.ACTIVE && !from.equals(new HashSet<>(p.distilledFrom))) {
                    toDistill.add(p);
                }
            }
        }
        // Playbooks whose lessons a change made obsolete, or that lost every lesson, go back to learning.
        for (Playbook p : byId.values()) {
            List<String> previous = p.lessonIds;
            boolean changed = previous.stream().anyMatch(outdatedIds::contains);
            Set<String> current = lessons.stream().filter(l -> p.id.equals(l.playbookId)).map(l -> l.id).collect(Collectors.toSet());
            long successes = current.stream().map(lessonById::get).filter(l -> l.verdict.success()).count();
            if (p.status == Playbook.Status.ACTIVE && (current.isEmpty() || changed && successes < cfg.minLessons)) {
                p.status = Playbook.Status.SUSPENDED;
                String change = previous.stream().filter(outdatedIds::contains).map(id -> lessonById.get(id).outdatedBy)
                        .filter(Objects::nonNull).findFirst().orElse(null);
                p.statusReason = change != null ? "Suspended by the change \"" + change + "\". It is rebuilt from fixes after the change."
                        : "No lessons left.";
                suspended++;
            }
            if (current.isEmpty()) {
                p.lessonIds = new ArrayList<>(previous.stream().filter(lessonById::containsKey).toList());
                p.successes = 0;
                p.failures = 0;
                p.confirmed = 0;
            }
            level(p, lessons, cfg, now);
        }
        neighbours(new ArrayList<>(byId.values()), lessons, cfg);

        int distilled = 0;
        String model = cfg.distillWithModel ? agentModel() : null;
        for (Playbook p : toDistill) {
            if (p.status != Playbook.Status.ACTIVE || p.editedBy != null) {
                continue;
            }
            List<Lesson> successes = lessons.stream().filter(l -> p.id.equals(l.playbookId) && l.verdict.success()).toList();
            if (successes.isEmpty()) {
                continue;
            }
            Distiller.Result r = distiller.distill(successes, model);
            p.title = r.title();
            p.summary = r.summary();
            p.steps = new ArrayList<>(r.steps());
            p.distilledBy = r.by();
            p.distilledFrom = new ArrayList<>(successes.stream().map(l -> l.id).toList());
            p.updatedAt = now;
            distilled++;
        }
        // Neighbour titles may have changed with the distillation.
        neighbours(new ArrayList<>(byId.values()), lessons, cfg);

        Consolidation report = new Consolidation(now, System.currentTimeMillis() - started, lessons.size(),
                (int) lessons.stream().filter(Lesson::counted).count(), outdatedIds.size(), byId.size(), created, updated,
                suspended, distilled, null);
        synchronized (this) {
            Map<String, Lesson> live = new HashMap<>();
            state.lessons.forEach(l -> live.put(l.id, l));
            for (Lesson l : lessons) {
                Lesson target = live.get(l.id);
                if (target != null) {
                    target.playbookId = l.playbookId;
                    target.outdatedBy = l.outdatedBy;
                    target.vector = l.vector;
                }
            }
            // A person may have approved or retired a playbook while this ran, or a spot check flagged it; those win.
            Map<String, Playbook> current = new HashMap<>();
            state.playbooks.forEach(p -> current.put(p.id, p));
            for (Playbook p : byId.values()) {
                Playbook c = current.get(p.id);
                if (c != null) {
                    p.approvedBy = c.approvedBy;
                    p.approvedAt = c.approvedAt;
                    p.reviewReason = c.reviewReason;
                    p.reviewSince = c.reviewSince;
                    if (c.editedBy != null || p.editedBy != null) {
                        // An edit, or a reset of one, made while this ran.
                        p.editedBy = c.editedBy;
                        p.editedAt = c.editedAt;
                        p.title = c.title;
                        p.summary = c.summary;
                        p.steps = c.steps;
                        p.actions = c.actions;
                        p.distilledBy = c.distilledBy;
                        p.distilledFrom = c.distilledFrom;
                    }
                    if (c.status == Playbook.Status.RETIRED) {
                        p.status = Playbook.Status.RETIRED;
                        p.statusReason = c.statusReason;
                    }
                    level(p, lessons, cfg, now);
                }
            }
            state.playbooks = new ArrayList<>(byId.values());
            state.lastRun = report;
            save();
        }
        return report;
    }

    /** A cluster being built: a centre, and the lessons nearest it. */
    static final class Group {
        final String id;
        float[] centroid;
        final List<Lesson> members = new ArrayList<>();

        Group(String id, float[] centroid) {
            this.id = id;
            this.centroid = centroid;
        }
    }

    /**
     * Two passes: each lesson joins the nearest group it is similar enough to, or starts its own; then centres are
     * recomputed and lessons reassigned, so the oldest lesson doesn't fix a group's centre forever. Existing playbooks
     * seed the groups, so a playbook keeps its identity as it learns.
     */
    static void cluster(List<Lesson> lessons, List<Group> groups, double threshold) {
        for (int pass = 0; pass < 2; pass++) {
            groups.forEach(g -> g.members.clear());
            for (Lesson l : lessons) {
                Group best = null;
                double bestSim = threshold;
                for (Group g : groups) {
                    if (g.centroid.length != l.vector.length) {
                        continue;
                    }
                    double s = cosine(l.vector, g.centroid);
                    if (s >= bestSim) {
                        best = g;
                        bestSim = s;
                    }
                }
                if (best == null) {
                    best = new Group(null, l.vector.clone());
                    groups.add(best);
                }
                best.members.add(l);
                // An existing playbook keeps its centre while lessons are assigned: the first lesson to arrive mustn't
                // replace what it already learned. New groups follow their members.
                if (pass == 0 && best.id == null) {
                    best.centroid = mean(best.members.stream().map(m -> m.vector).toList());
                }
            }
            for (Group g : groups) {
                if (!g.members.isEmpty()) {
                    g.centroid = mean(g.members.stream().map(m -> m.vector).toList());
                }
            }
            // Groups emptied by reassignment that no playbook owns are dropped.
            groups.removeIf(g -> g.id == null && g.members.isEmpty());
        }
    }

    private void fill(Playbook p, Group g, AppSettings.Playbooks cfg, Instant now) {
        List<Lesson> successes = g.members.stream().filter(l -> l.verdict.success()).toList();
        p.centroid = g.centroid;
        p.lessonIds = new ArrayList<>(g.members.stream().map(l -> l.id).toList());
        p.successes = successes.size();
        p.failures = (int) g.members.stream().filter(l -> l.verdict == Lesson.Verdict.REOPENED).count();
        p.confirmed = (int) g.members.stream().filter(l -> l.verdict == Lesson.Verdict.CONFIRMED).count();
        p.lastUsed = g.members.stream().map(l -> l.resolvedAt).filter(Objects::nonNull).max(Instant::compareTo).orElse(null);
        p.radius = round(successes.stream().mapToDouble(l -> cosine(l.vector, g.centroid)).min().orElse(1));
        p.product = mostCommon(g.members, l -> l.product);
        p.cues = cues(successes);
        p.sources = new ArrayList<>(g.members.stream().flatMap(l -> l.sources.stream()).distinct().limit(10).toList());
        // Actions are learned only from the AI's own fixes: staff and history fixes don't say which actions ran.
        List<Lesson> own = successes.stream().filter(l -> l.by == Lesson.By.AI && !l.fromHistory).toList();
        Map<String, Long> ran = own.stream().flatMap(l -> l.actions.stream().distinct())
                .collect(Collectors.groupingBy(a -> a, LinkedHashMap::new, Collectors.counting()));
        if (p.editedBy == null) {
            p.actions = new ArrayList<>(ran.entrySet().stream().filter(e -> e.getValue() * 2 >= own.size())
                    .map(Map.Entry::getKey).toList());
        }
        if (p.title == null) {
            p.title = Distiller.rules(successes.isEmpty() ? g.members : successes).title();
        }
        p.updatedAt = now;
    }

    /** Works out the level from the record, the settings and a person's approval. */
    private void level(Playbook p, List<Lesson> lessons, AppSettings.Playbooks cfg, Instant now) {
        p.readyForReflex = false;
        if (p.status != Playbook.Status.ACTIVE) {
            p.level = Playbook.Level.LEARNING;
            p.levelReason = p.status == Playbook.Status.RETIRED ? "Retired." : "Suspended.";
            return;
        }
        int n = p.successes + p.failures;
        double rate = p.successRate();
        double reopenRate = n == 0 ? 0 : (double) p.failures / n;
        Playbook.Level level;
        String reason;
        if (p.successes >= cfg.reflexMinSuccesses && rate >= cfg.reflexMinRate && reopenRate <= cfg.reflexMaxReopenRate) {
            if (cfg.reflexRequiresApproval && p.approvedBy == null) {
                level = Playbook.Level.ASSISTED;
                p.readyForReflex = true;
                reason = "Qualifies for Reflex; waiting for a person to approve it.";
            } else {
                level = Playbook.Level.REFLEX;
                reason = String.format(Locale.ROOT, "%d fixes, %.0f%% success.", p.successes, rate * 100);
            }
        } else if (p.successes >= cfg.assistedMinSuccesses && rate >= cfg.assistedMinRate) {
            level = Playbook.Level.ASSISTED;
            reason = String.format(Locale.ROOT, "%d fixes, %.0f%% success. Reflex needs %d at %.0f%%.", p.successes,
                    rate * 100, cfg.reflexMinSuccesses, cfg.reflexMinRate * 100);
        } else {
            level = Playbook.Level.LEARNING;
            reason = p.successes < cfg.assistedMinSuccesses
                    ? p.successes + " of " + cfg.assistedMinSuccesses + " fixes needed to assist."
                    : String.format(Locale.ROOT, "%.0f%% success; %.0f%% needed to assist.", rate * 100, cfg.assistedMinRate * 100);
        }
        // Two failures in a row, or a long time unused, cost a level.
        List<Lesson> recent = lessons.stream().filter(l -> p.id.equals(l.playbookId) && l.counted())
                .sorted(Comparator.comparing((Lesson l) -> l.resolvedAt).reversed()).limit(2).toList();
        if (level != Playbook.Level.LEARNING && recent.size() == 2 && recent.stream().allMatch(l -> l.verdict == Lesson.Verdict.REOPENED)) {
            level = Playbook.Level.values()[level.ordinal() - 1];
            reason = "Dropped a level: the last two fixes didn't hold.";
            p.readyForReflex = false;
        } else if (level != Playbook.Level.LEARNING && p.lastUsed != null && p.lastUsed.isBefore(now.minus(Duration.ofDays(cfg.fadeDays)))) {
            level = Playbook.Level.values()[level.ordinal() - 1];
            reason = "Dropped a level: unused for over " + cfg.fadeDays + " days.";
            p.readyForReflex = false;
        }
        if (level == Playbook.Level.REFLEX && p.reviewReason != null) {
            level = Playbook.Level.ASSISTED;
            reason = "Held at Assisted: " + p.reviewReason + " Approve it to restore Reflex.";
        }
        p.level = level;
        p.levelReason = reason;
    }

    /** For each playbook, the nearest other one in its category and the words that tell them apart. */
    private void neighbours(List<Playbook> playbooks, List<Lesson> lessons, AppSettings.Playbooks cfg) {
        Map<String, Set<String>> vocabulary = new HashMap<>();
        for (Lesson l : lessons) {
            if (l.playbookId != null) {
                vocabulary.computeIfAbsent(l.playbookId, k -> new HashSet<>()).addAll(terms(l.problem));
            }
        }
        for (Playbook p : playbooks) {
            p.neighbour = null;
            if (p.centroid == null) {
                continue;
            }
            Playbook near = null;
            double nearSim = -1;
            for (Playbook o : playbooks) {
                if (o != p && o.category.equals(p.category) && o.centroid != null && o.centroid.length == p.centroid.length
                        && o.status != Playbook.Status.RETIRED) {
                    double s = cosine(p.centroid, o.centroid);
                    if (s > nearSim) {
                        near = o;
                        nearSim = s;
                    }
                }
            }
            // Only a playbook close enough to be confused with this one; distant ones would add noise, not caution.
            if (near == null || nearSim < cfg.similarity - 0.05) {
                continue;
            }
            Set<String> own = vocabulary.getOrDefault(p.id, Set.of());
            List<String> distinct = near.cues.stream().filter(w -> !own.contains(w)).limit(4).toList();
            if (!distinct.isEmpty()) {
                p.neighbour = new Playbook.Neighbour(near.id, near.title, round(nearSim), distinct);
            }
        }
    }

    // ---- Reading and managing ----

    public Overview overview() {
        refreshVerdicts();
        synchronized (this) {
            List<Lesson> ls = state.lessons;
            List<Playbook> ps = state.playbooks;
            Stats stats = new Stats(ls.size(), count(ls, l -> l.verdict == Lesson.Verdict.PENDING),
                    count(ls, l -> l.verdict == Lesson.Verdict.CONFIRMED), count(ls, l -> l.verdict == Lesson.Verdict.HELD),
                    count(ls, l -> l.verdict == Lesson.Verdict.REOPENED), count(ls, l -> l.by == Lesson.By.AI),
                    count(ls, l -> l.by == Lesson.By.STAFF), count(ls, l -> l.afterHandoff), count(ls, l -> l.fromHistory),
                    count(ls, l -> l.outdatedBy != null), ps.size(),
                    count(ps, p -> p.status == Playbook.Status.ACTIVE && p.level == Playbook.Level.LEARNING),
                    count(ps, p -> p.status == Playbook.Status.ACTIVE && p.level == Playbook.Level.ASSISTED),
                    count(ps, p -> p.status == Playbook.Status.ACTIVE && p.level == Playbook.Level.REFLEX),
                    count(ps, p -> p.readyForReflex), count(ps, p -> p.status == Playbook.Status.SUSPENDED),
                    count(ps, p -> p.status == Playbook.Status.RETIRED));
            List<Playbook> sorted = ps.stream()
                    .sorted(Comparator.comparing((Playbook p) -> p.status).thenComparing(p -> -p.level.ordinal())
                            .thenComparing(p -> -p.successes).thenComparing(p -> p.id)).toList();
            Collection<SpotCheck> sc = state.spotChecks.values();
            Spot spot = new Spot(sc.size(), (int) sc.stream().filter(SpotCheck::agreed).count(),
                    (int) sc.stream().filter(c -> !c.agreed() && !c.inconclusive()).count(),
                    (int) sc.stream().filter(SpotCheck::inconclusive).count());
            return new Overview(stats, shadow(), acted(), spot, copy(sorted, Playbook.class), state.lastRun, consolidating.get(), cfg());
        }
    }

    private Acted acted() {
        Map<String, List<Lesson>> byTicket = state.lessons.stream().collect(Collectors.groupingBy(l -> l.ticket));
        int fellBack = 0, judged = 0, succeeded = 0;
        for (Map.Entry<String, Use> e : state.uses.entrySet()) {
            if (e.getValue().fellBack()) {
                fellBack++;
            }
            Lesson l = byTicket.getOrDefault(e.getKey(), List.of()).stream().filter(Lesson::counted)
                    .max(Comparator.comparing(x -> x.resolvedAt)).orElse(null);
            if (l != null) {
                judged++;
                if (l.verdict.success()) {
                    succeeded++;
                }
            }
        }
        return new Acted(state.uses.size(), fellBack, judged, succeeded, judged == 0 ? null : round((double) succeeded / judged));
    }

    private Shadow shadow() {
        Map<String, List<Lesson>> byTicket = state.lessons.stream().collect(Collectors.groupingBy(l -> l.ticket));
        int wouldUse = 0, reflex = 0, judged = 0, agreed = 0;
        for (Map.Entry<String, Recognition> e : state.shadow.entrySet()) {
            Recognition r = e.getValue();
            if (r.path() == Recognition.Path.SLOW) {
                continue;
            }
            wouldUse++;
            if (r.path() == Recognition.Path.REFLEX) {
                reflex++;
            }
            Lesson l = byTicket.getOrDefault(e.getKey(), List.of()).stream().filter(Lesson::counted)
                    .max(Comparator.comparing(x -> x.resolvedAt)).orElse(null);
            if (l != null) {
                judged++;
                if (l.verdict.success() && r.playbookId().equals(l.playbookId)) {
                    agreed++;
                }
            }
        }
        return new Shadow(state.shadow.size(), wouldUse, reflex, judged, agreed, judged == 0 ? null : round((double) agreed / judged));
    }

    public synchronized Detail detail(String id) {
        Playbook p = require(id);
        List<Lesson> ls = state.lessons.stream().filter(l -> id.equals(l.playbookId) || p.lessonIds.contains(l.id))
                .sorted(Comparator.comparing((Lesson l) -> l.resolvedAt).reversed()).toList();
        List<Map.Entry<String, Recognition>> recs = state.shadow.entrySet().stream()
                .filter(e -> id.equals(e.getValue().playbookId())).map(e -> Map.entry(e.getKey(), e.getValue())).toList();
        return new Detail(copy(List.of(p), Playbook.class).get(0), copy(ls, Lesson.class), recs);
    }

    public synchronized Playbook approve(String id, String by) {
        Playbook p = require(id);
        p.approvedBy = by;
        p.approvedAt = clock.get();
        p.reviewReason = null;
        p.reviewSince = null;
        relevel(p);
        return p;
    }

    public synchronized Playbook revokeApproval(String id) {
        Playbook p = require(id);
        p.approvedBy = null;
        p.approvedAt = null;
        relevel(p);
        return p;
    }

    public synchronized Playbook retire(String id, String by) {
        Playbook p = require(id);
        p.status = Playbook.Status.RETIRED;
        p.statusReason = "Retired by " + by + ".";
        relevel(p);
        return p;
    }

    public synchronized Playbook reinstate(String id) {
        Playbook p = require(id);
        p.status = Playbook.Status.ACTIVE;
        p.statusReason = null;
        relevel(p);
        return p;
    }

    /** Forgets every lesson, playbook and recognition. */
    public synchronized void reset() {
        state.lessons.clear();
        state.playbooks.clear();
        state.shadow.clear();
        state.uses.clear();
        state.spotChecks.clear();
        state.nextNumber = 1;
        state.sinceConsolidation = 0;
        state.lastRun = null;
        save();
    }

    private void relevel(Playbook p) {
        level(p, state.lessons, cfg(), clock.get());
        save();
    }

    /** A copy of the playbook, or null. */
    public synchronized Playbook playbook(String id) {
        return state.playbooks.stream().filter(p -> p.id.equals(id)).findFirst()
                .map(p -> copy(List.of(p), Playbook.class).get(0)).orElse(null);
    }

    /** Records that a run acted on a playbook, so its outcome counts toward how well acting works. */
    public void used(String ticket, Playbook p, Recognition.Path path, boolean fellBack, int score) {
        synchronized (this) {
            state.uses.remove(ticket);
            state.uses.put(ticket, new Use(p.id, p.title, path, fellBack, score, clock.get()));
            while (state.uses.size() > MAX_SHADOW) {
                state.uses.remove(state.uses.keySet().iterator().next());
            }
            state.playbooks.stream().filter(x -> x.id.equals(p.id)).findFirst().ifPresent(x -> x.lastUsed = clock.get());
            save();
        }
    }

    /**
     * Compares a Reflex run's playbook with the full pipeline's plan for the same ticket. They agree when the plan
     * runs the same actions, shares a source with the playbook (if it has any), and describes largely the same steps.
     * A disagreement holds the playbook at Assisted until a person approves it again.
     *
     * @param actions   the full plan's actions the ticket gives reason for
     * @param confident the full plan scored high enough to give the requester
     */
    public SpotCheck spotCheck(String ticket, String playbookId, List<String> actions, List<String> sources,
                               List<String> steps, boolean confident) {
        SpotCheck sc;
        synchronized (this) {
            Playbook p = require(playbookId);
            if (!confident || steps.isEmpty()) {
                sc = new SpotCheck(p.id, false, true, "The full pipeline found no confident plan, so there was nothing to compare.",
                        clock.get());
            } else {
                List<String> problems = new ArrayList<>();
                if (!new HashSet<>(p.actions).equals(new HashSet<>(actions))) {
                    problems.add("actions differ (playbook: " + (p.actions.isEmpty() ? "none" : String.join(", ", p.actions))
                            + "; full pipeline: " + (actions.isEmpty() ? "none" : String.join(", ", actions)) + ")");
                }
                if (!p.sources.isEmpty() && sources.stream().noneMatch(p.sources::contains)) {
                    problems.add("no source in common (full pipeline cited " + (sources.isEmpty() ? "none" : String.join(", ", sources)) + ")");
                }
                double overlap = overlap(terms(String.join(" ", p.steps.stream().map(Playbook.Step::text).toList())),
                        terms(String.join(" ", steps)));
                if (overlap < 0.3) {
                    problems.add(String.format(Locale.ROOT, "different steps (%.0f%% of words shared)", overlap * 100));
                }
                sc = new SpotCheck(p.id, problems.isEmpty(), false, problems.isEmpty()
                        ? String.format(Locale.ROOT, "The full pipeline agreed: same actions, %.0f%% of step words shared.", overlap * 100)
                        : "The full pipeline disagreed: " + String.join("; ", problems) + ".", clock.get());
                if (!sc.agreed()) {
                    p.reviewReason = "a spot check on " + ticket + " disagreed: " + String.join("; ", problems) + ".";
                    p.reviewSince = clock.get();
                    level(p, state.lessons, cfg(), clock.get());
                }
            }
            state.spotChecks.remove(ticket);
            state.spotChecks.put(ticket, sc);
            while (state.spotChecks.size() > MAX_SHADOW) {
                state.spotChecks.remove(state.spotChecks.keySet().iterator().next());
            }
            save();
        }
        return sc;
    }

    /** A person's version of a playbook's wording and fix. */
    public record Edit(String title, String summary, List<Playbook.Step> steps, List<String> actions) {}

    /**
     * Replaces the playbook's title, summary, steps and actions with a person's version. Steps go to every requester
     * the playbook matches, so personal details are refused rather than masked.
     */
    public synchronized Playbook edit(String id, Edit e, String by) {
        Playbook p = require(id);
        if (e.steps() == null || e.steps().isEmpty()) {
            throw new IllegalArgumentException("A playbook needs at least one step.");
        }
        if (e.steps().size() > 10) {
            throw new IllegalArgumentException("A playbook can have at most 10 steps.");
        }
        String title = e.title() == null ? "" : e.title().trim();
        if (title.isEmpty() || title.length() > 120) {
            throw new IllegalArgumentException("The title must be 1 to 120 characters.");
        }
        String summary = e.summary() == null ? "" : e.summary().trim();
        if (summary.length() > 400) {
            throw new IllegalArgumentException("The summary can be at most 400 characters.");
        }
        AppSettings.Privacy privacy = settings.get().privacy;
        checkPersonal("The title", title, privacy);
        checkPersonal("The summary", summary, privacy);
        List<Playbook.Step> steps = new ArrayList<>();
        for (int i = 0; i < e.steps().size(); i++) {
            Playbook.Step s = e.steps().get(i);
            String text = s == null || s.text() == null ? "" : s.text().trim();
            if (text.isEmpty() || text.length() > 400) {
                throw new IllegalArgumentException("Step " + (i + 1) + " must be 1 to 400 characters.");
            }
            String type = s.type() == null ? "" : s.type().trim().toUpperCase(Locale.ROOT);
            if (!type.equals("USER") && !type.equals("STAFF")) {
                throw new IllegalArgumentException("Step " + (i + 1) + " must be done by the requester (USER) or staff (STAFF).");
            }
            checkPersonal("Step " + (i + 1), text, privacy);
            steps.add(new Playbook.Step(type, text));
        }
        List<String> actions = new ArrayList<>();
        for (String a : e.actions() == null ? List.<String>of() : e.actions()) {
            Action action = Action.byId(a);
            if (action == null || !action.appliesTo(Ticket.Category.valueOf(p.category))) {
                throw new IllegalArgumentException("\"" + a + "\" isn't an action for " + p.category + " tickets.");
            }
            if (!actions.contains(action.id)) {
                actions.add(action.id);
            }
        }
        p.title = title;
        p.summary = summary;
        p.steps = steps;
        p.actions = actions;
        p.editedBy = by;
        p.editedAt = clock.get();
        p.distilledBy = "person";
        p.updatedAt = clock.get();
        save();
        return copy(List.of(p), Playbook.class).get(0);
    }

    /** Drops a person's edit: the next consolidation writes the steps and actions from the fixes again. */
    public synchronized Playbook resetEdit(String id) {
        Playbook p = require(id);
        p.editedBy = null;
        p.editedAt = null;
        p.distilledFrom = new ArrayList<>();
        save();
        consolidateAsync();
        return copy(List.of(p), Playbook.class).get(0);
    }

    private void checkPersonal(String what, String text, AppSettings.Privacy privacy) {
        PiiRedactor.Result r = redactor.redact(text, privacy, Set.of());
        if (r.total() > 0) {
            throw new IllegalArgumentException(what + " contains personal details (" + String.join(", ", r.counts().keySet())
                    + "). Playbooks are shown to every requester they match, so leave them out.");
        }
    }

    /** Shared words over the smaller set's size. */
    static double overlap(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0;
        }
        long shared = a.stream().filter(b::contains).count();
        return (double) shared / Math.min(a.size(), b.size());
    }

    private Playbook require(String id) {
        return state.playbooks.stream().filter(p -> p.id.equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Playbook " + id + " doesn't exist."));
    }

    private String agentModel() {
        AppSettings s = settings.get();
        return s.agent.model.isBlank() ? s.generation.model : s.agent.model;
    }

    // ---- Helpers ----

    /** Lowercase words of three letters or more, without common words and masking placeholders. */
    static Set<String> terms(String text) {
        Set<String> out = new HashSet<>();
        if (text == null) {
            return out;
        }
        for (String w : text.toLowerCase(Locale.ROOT).replaceAll("\\[[^]]*]", " ").split("[^\\p{L}\\p{N}'-]+")) {
            String v = w.replaceAll("^['-]+|['-]+$", "");
            if (v.length() >= 3 && !STOP.contains(v) && !v.chars().allMatch(Character::isDigit)) {
                out.add(v);
            }
        }
        return out;
    }

    /** Words in at least half of the fixes' problem texts (and at least two), most frequent first. */
    static List<String> cues(List<Lesson> successes) {
        Map<String, Integer> df = new HashMap<>();
        successes.forEach(l -> terms(l.problem).forEach(w -> df.merge(w, 1, Integer::sum)));
        int min = Math.max(2, (successes.size() + 1) / 2);
        return df.entrySet().stream().filter(e -> e.getValue() >= min)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .map(Map.Entry::getKey).limit(8).toList();
    }

    static double cosine(float[] a, float[] b) {
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return na == 0 || nb == 0 ? 0 : dot / Math.sqrt(na * nb);
    }

    static float[] mean(List<float[]> vectors) {
        float[] m = new float[vectors.get(0).length];
        for (float[] v : vectors) {
            double n = 0;
            for (float x : v) {
                n += x * x;
            }
            double norm = n == 0 ? 1 : Math.sqrt(n);
            for (int i = 0; i < m.length; i++) {
                m[i] += (float) (v[i] / norm);
            }
        }
        for (int i = 0; i < m.length; i++) {
            m[i] /= vectors.size();
        }
        return m;
    }

    private static <T> String mostCommon(List<T> items, Function<T, String> key) {
        return items.stream().map(key).filter(Objects::nonNull)
                .collect(Collectors.groupingBy(x -> x, Collectors.counting())).entrySet().stream()
                .max(Map.Entry.<String, Long>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                .map(Map.Entry::getKey).orElse(null);
    }

    private static <T> int count(List<T> items, java.util.function.Predicate<T> p) {
        return (int) items.stream().filter(p).count();
    }

    private static boolean after(Instant a, Instant b) {
        return a != null && (b == null || a.isAfter(b));
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    private static <T> List<T> copy(List<T> items, Class<T> type) {
        List<T> out = new ArrayList<>();
        for (T item : items) {
            out.add(JSON.readValue(JSON.writeValueAsString(item), type));
        }
        return out;
    }

    private State load() {
        if (!Files.exists(file)) {
            return new State();
        }
        try {
            return JSON.readValue(file.toFile(), State.class);
        } catch (RuntimeException e) {
            log.warn("Couldn't read {}; starting with no experience", file, e);
            return new State();
        }
    }

    private void save() {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(tmp, JSON.writeValueAsString(state));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
