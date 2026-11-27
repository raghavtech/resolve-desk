package com.resolvedesk.web;

import com.resolvedesk.agent.AgentRun;
import com.resolvedesk.agent.AgentRunStore;
import com.resolvedesk.agent.ResolverAgent;
import com.resolvedesk.auth.CurrentUser;
import com.resolvedesk.incident.Viewer;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.incident.IncidentIndex;
import com.resolvedesk.incident.IncidentQuery;
import com.resolvedesk.incident.IncidentSearchResult;
import com.resolvedesk.incident.IncidentSearchService;
import com.resolvedesk.incident.ResolutionService;
import com.resolvedesk.incident.Ticket;
import com.resolvedesk.incident.TicketJournal;
import com.resolvedesk.incident.TicketService;
import com.resolvedesk.incident.TriageService;
import com.resolvedesk.org.Directory;
import com.resolvedesk.org.Person;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** The employee ticketing desk, and the similar-incident search behind its suggested resolutions. */
@RestController
@RequestMapping("/api/tickets")
public class TicketController {
    private final IncidentIndex index;
    private final TicketService tickets;
    private final IncidentSearchService search;
    private final ResolutionService resolution;
    private final TriageService triage;
    private final TicketJournal journal;
    private final ResolverAgent agent;
    private final AgentRunStore runs;
    private final com.resolvedesk.agent.AgentTraceStore traces;
    private final Directory directory;
    private final SettingsService settings;
    private final com.resolvedesk.experience.ExperienceService experience;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "resolve");
        t.setDaemon(true);
        return t;
    });

    public TicketController(IncidentIndex index, TicketService tickets, IncidentSearchService search, ResolutionService resolution,
                            TriageService triage, TicketJournal journal, ResolverAgent agent, AgentRunStore runs,
                            com.resolvedesk.agent.AgentTraceStore traces, Directory directory, SettingsService settings,
                            com.resolvedesk.experience.ExperienceService experience) {
        this.traces = traces;
        this.experience = experience;
        this.index = index;
        this.tickets = tickets;
        this.search = search;
        this.resolution = resolution;
        this.triage = triage;
        this.journal = journal;
        this.agent = agent;
        this.runs = runs;
        this.directory = directory;
        this.settings = settings;
    }

    /**
     * Employees only ever see their own tickets. Staff see all, and can narrow to one assignee: "me", "ai" or an id.
     */
    @GetMapping
    public IncidentIndex.Page list(@RequestParam(required = false) String category,
                                   @RequestParam(required = false) String state,
                                   @RequestParam(required = false) String assignedTo,
                                   @RequestParam(defaultValue = "0") int offset,
                                   @RequestParam(defaultValue = "50") int limit) {
        Person me = CurrentUser.get();
        String assignee = assignedTo == null || assignedTo.isBlank() ? null
                : assignedTo.equals("me") ? me.id() : assignedTo.equals("ai") ? Directory.AI_ID : assignedTo;
        IncidentIndex.Filter f = new IncidentIndex.Filter(
                category == null || category.isBlank() ? null : Ticket.Category.parse(category),
                state == null || state.isBlank() ? null : Ticket.State.valueOf(state),
                me.staff() ? null : me.id(), me.staff() ? assignee : null, Viewer.of(me));
        return index.list(f, Math.max(0, offset), Math.max(1, Math.min(limit, 500)));
    }

    @GetMapping("/stats")
    public IncidentIndex.Stats stats() {
        return index.stats();
    }

    @GetMapping("/{number}")
    public Ticket get(@PathVariable String number) {
        return visible(number);
    }

    public record TriageRequest(@jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max = 1000) String shortDescription,
                                @jakarta.validation.constraints.Size(max = 20000) String description, String category) {}

    /** Predicted category, sub-category and priority, for the new-ticket form. */
    @PostMapping("/triage")
    public TriageService.Triage triage(@Valid @RequestBody TriageRequest req) {
        return triage.predict(req.shortDescription(), req.description(), req.category());
    }

    /**
     * Files a ticket for the signed-in person. With category "AUTO" the resolver triages it first. New tickets go
     * to the AI specialist when that's switched on; otherwise they wait in the service desk queue.
     */
    @PostMapping
    public Ticket create(@Valid @RequestBody TicketService.NewTicket req) {
        Person me = CurrentUser.get();
        var cfg = settings.get().agent;
        boolean aiPicksUp = cfg.enabled && cfg.autoPickup;
        TicketService.NewTicket r = req;
        boolean auto = req.category() == null || req.category().isBlank() || req.category().equalsIgnoreCase("AUTO");
        if (auto || (!aiPicksUp && (req.subCategory() == null || req.priority() == null))) {
            TriageService.Triage tr = triage.predict(req.shortDescription(), req.description(), auto ? null : req.category());
            r = new TicketService.NewTicket(req.shortDescription(), req.description(), auto ? tr.category() : req.category(),
                    null, req.product(), req.location(), req.subCategory() != null ? req.subCategory() : tr.subCategory(),
                    req.priority() != null ? req.priority() : tr.priority().name());
        }
        if (r.location() == null || r.location().isBlank()) {
            r = new TicketService.NewTicket(r.shortDescription(), r.description(), r.category(), null, r.product(),
                    me.location(), r.subCategory(), r.priority());
        }
        Ticket t = tickets.create(r, me.id(), me.name());
        if (aiPicksUp) {
            agent.submit(t.number(), "new ticket");
        } else {
            t = tickets.assign(t.number(), Ticket.State.NEW, com.resolvedesk.agent.Routing.group(t.category(), t.subCategory()), null);
        }
        return t;
    }

    /** A person resolves it. The resolution also goes to the requester as a comment. */
    @PostMapping("/{number}/resolve")
    public Ticket resolve(@PathVariable String number, @Valid @RequestBody TicketService.Resolution req) {
        Person me = CurrentUser.get();
        Ticket before = visible(number);
        String group = req.assignmentGroup() != null && !req.assignmentGroup().isBlank() ? req.assignmentGroup()
                : before.assignmentGroup() != null ? before.assignmentGroup() : me.groups().isEmpty() ? null : me.groups().get(0);
        Ticket t = tickets.resolveAs(number, req.resolution(), group, me.id());
        journal.add(number, TicketJournal.Kind.COMMENT, me.id(), me.name(), me.role().name(),
                "Resolved:\n" + req.resolution().trim(), "resolution");
        notifyRequester(t, "Resolved: " + t.shortDescription(), me.name() + " resolved your ticket:\n\n" + req.resolution().trim());
        try {
            experience.resolved(number, false);
        } catch (RuntimeException e) {
            // Experience is a side record; resolving must not fail because of it.
        }
        return t;
    }

    @PostMapping("/{number}/reopen")
    public Ticket reopen(@PathVariable String number) {
        Person me = CurrentUser.get();
        Ticket before = visible(number);
        Ticket t = tickets.reopen(number);
        experience.reopened(number);
        journal.add(number, TicketJournal.Kind.WORK_NOTE, me.id(), me.name(), me.role().name(), "Reopened by " + me.name() + ".", "reopen");
        if (Directory.AI_ID.equals(before.assignedTo())) {
            agent.reopened(t, me);
            t = index.get(number);
        }
        return t;
    }

    /** Staff: take the ticket, give it to someone, or send it (back) to the AI specialist. */
    public record Assign(String assignee, String group) {}

    @PostMapping("/{number}/assign")
    public Ticket assign(@PathVariable String number, @RequestBody Assign req) {
        Person me = CurrentUser.get();
        Ticket t = visible(number);
        String who = req.assignee() == null || req.assignee().isBlank() ? null
                : req.assignee().equals("me") ? me.id() : req.assignee().equals("ai") ? Directory.AI_ID : req.assignee();
        if (who != null && directory.get(who) == null) {
            throw new IllegalArgumentException("No such person: " + who);
        }
        String group = req.group() != null && !req.group().isBlank() ? req.group() : t.assignmentGroup();
        if (Directory.AI_ID.equals(who)) {
            if (!agent.submit(number, "sent by " + me.name())) {
                throw new IllegalArgumentException("The AI specialist is off, or already working on this ticket.");
            }
            journal.add(number, TicketJournal.Kind.WORK_NOTE, me.id(), me.name(), me.role().name(),
                    "Sent to the AI specialist by " + me.name() + ".", "assign");
            return t;
        }
        Ticket next = tickets.assign(number, Ticket.State.IN_PROGRESS, group, who);
        Person p = directory.get(who);
        journal.add(number, TicketJournal.Kind.WORK_NOTE, me.id(), me.name(), me.role().name(),
                "Assigned to " + (p == null ? "nobody" : p.name()) + (group == null ? "" : " in " + group) + " by " + me.name() + ".", "assign");
        return next;
    }

    public record AccessChange(boolean restricted, List<String> groups) {}

    /**
     * Staff who can see a ticket choose who else may: public, or restricted to some groups. The rules never change
     * it afterwards, and the change is noted on the ticket.
     */
    @PostMapping("/{number}/access")
    public Ticket access(@PathVariable String number, @RequestBody AccessChange req) {
        Person me = CurrentUser.get();
        visible(number);
        if (!me.staff()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only support staff can change who sees a ticket.");
        }
        Ticket t = tickets.setAccess(number, req.restricted(), req.groups(), me.name());
        journal.add(number, TicketJournal.Kind.WORK_NOTE, me.id(), me.name(), me.role().name(), req.restricted()
                ? "Restricted to " + String.join(", ", t.access().groups()) + " by " + me.name() + "."
                : "Made visible to all support staff by " + me.name() + ".", "access");
        return t;
    }

    /** Comments, plus work notes for staff. */
    @GetMapping("/{number}/journal")
    public List<TicketJournal.Entry> journal(@PathVariable String number) {
        visible(number);
        return journal.list(number, CurrentUser.get().staff());
    }

    public record NewEntry(@jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max = 20000) String text,
                           TicketJournal.Kind kind) {}

    /**
     * Employees can only comment. A requester's reply to the AI's question sends the ticket back to the AI.
     */
    @PostMapping("/{number}/comments")
    public TicketJournal.Entry comment(@PathVariable String number, @Valid @RequestBody NewEntry req) {
        Person me = CurrentUser.get();
        Ticket t = visible(number);
        TicketJournal.Kind kind = me.staff() && req.kind() != null ? req.kind() : TicketJournal.Kind.COMMENT;
        TicketJournal.Entry e = journal.add(number, kind, me.id(), me.name(), me.role().name(), req.text(), null);
        if (kind == TicketJournal.Kind.COMMENT && me.id().equals(t.requesterId())) {
            agent.replied(number);
        } else if (kind == TicketJournal.Kind.COMMENT && me.staff()) {
            notifyRequester(t, "Update on " + t.number() + ": " + t.shortDescription(), me.name() + " wrote:\n\n" + req.text().trim());
        }
        return e;
    }

    public record Confirm(boolean fixed) {}

    /** The requester says whether the AI's steps fixed the problem. */
    @PostMapping("/{number}/confirm")
    public AgentRun confirm(@PathVariable String number, @RequestBody Confirm req) {
        Person me = CurrentUser.get();
        Ticket t = visible(number);
        if (!me.id().equals(t.requesterId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the requester can confirm the fix.");
        }
        return agent.confirm(number, req.fixed(), me);
    }

    /**
     * The AI specialist's latest run. Staff get everything. Requesters get the outcome and the timeline titles,
     * without the critic's reasoning or the work-note material.
     */
    @GetMapping("/{number}/agent")
    public Map<String, Object> agentRun(@PathVariable String number) {
        visible(number);
        Person me = CurrentUser.get();
        AgentRun run = runs.latest(number);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("busy", agent.busy(number));
        if (run == null) {
            out.put("run", null);
            return out;
        }
        if (me.staff()) {
            out.put("run", run);
            out.put("history", runs.runs(number).size());
            return out;
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("status", run.status);
        view.put("awaitingReply", run.awaitingReply);
        view.put("startedAt", run.startedAt);
        view.put("finishedAt", run.finishedAt);
        view.put("steps", run.steps.stream().map(s -> Map.of("role", s.role(), "title", s.title(), "at", s.at())).toList());
        view.put("actions", run.actions.stream().map(a -> Map.of("label", a.label, "status", a.status)).toList());
        out.put("run", view);
        return out;
    }

    /**
     * The ticket, if the signed-in person may see it: employees only their own, staff every ticket except restricted
     * cases outside their groups.
     */
    private Ticket visible(String number) {
        Ticket t = index.get(number);
        Person me = CurrentUser.get();
        if (t == null || (!me.staff() && !me.id().equals(t.requesterId())) || !Viewer.of(me).canSee(t)) {
            // Not found either way, so employees can't probe for other people's ticket numbers.
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ticket " + number + " doesn't exist.");
        }
        return t;
    }

    private void notifyRequester(Ticket t, String subject, String body) {
        if (t.requesterId() != null && directory.get(t.requesterId()) != null) {
            directory.send(t.requesterId(), subject, body, t.number());
        }
    }

    @PostMapping("/import")
    public TicketService.ImportReport importFile(@RequestParam("file") MultipartFile file,
                                                 @RequestParam(defaultValue = "false") boolean replace) throws IOException {
        if (replace) {
            journal.deleteAll();
            runs.deleteAll();
            traces.deleteAll();
        }
        return tickets.importFile(file.getOriginalFilename(), new String(file.getBytes(), StandardCharsets.UTF_8), replace);
    }

    @PostMapping("/import/sample")
    public TicketService.ImportReport importSample(@RequestParam(defaultValue = "true") boolean replace) {
        if (replace) {
            journal.deleteAll();
            runs.deleteAll();
            traces.deleteAll();
        }
        return tickets.importSample(replace);
    }

    @DeleteMapping
    public Map<String, Boolean> deleteAll() {
        index.wipe();
        journal.deleteAll();
        runs.deleteAll();
        traces.deleteAll();
        return Map.of("deleted", true);
    }

    /** Ranked similar incidents only, without generating steps. */
    @PostMapping("/similar")
    public IncidentSearchResult similar(@Valid @RequestBody IncidentQuery q) {
        return search.search(q, Viewer.of(CurrentUser.get()));
    }

    /** Streams "sources", "token" and "done" events, like /api/ask. */
    @PostMapping(value = "/suggest", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter suggest(@Valid @RequestBody IncidentQuery q) {
        Viewer viewer = Viewer.of(CurrentUser.get());
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean cancelled = new AtomicBoolean();
        emitter.onCompletion(() -> cancelled.set(true));
        emitter.onError(e -> cancelled.set(true));
        emitter.onTimeout(() -> cancelled.set(true));
        pool.submit(() -> {
            try {
                resolution.resolve(q, viewer, (name, data) -> send(emitter, name, data, cancelled), cancelled::get);
            } catch (ClientGone e) {
                // Nothing to tell a client that left.
            } catch (RuntimeException e) {
                try {
                    send(emitter, "failure", Map.of("error", String.valueOf(e.getMessage())), cancelled);
                } catch (ClientGone ignored) {
                    // The client left while the error was being reported.
                }
            }
            emitter.complete();
        });
        return emitter;
    }

    private static final class ClientGone extends RuntimeException {}

    private static void send(SseEmitter emitter, String name, Object data, AtomicBoolean cancelled) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            cancelled.set(true);
            throw new ClientGone();
        }
    }
}
