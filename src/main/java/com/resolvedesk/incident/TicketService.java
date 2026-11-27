package com.resolvedesk.incident;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

@Service
public class TicketService {
    static final String SAMPLE = "incidents/sample-tickets.json";

    private final IncidentIndex index;
    private final java.util.function.UnaryOperator<Ticket> access;
    private Supplier<Instant> clock = Instant::now;

    /** Without access rules: every ticket stays as given. For tests and tools. */
    public TicketService(IncidentIndex index) {
        this.index = index;
        this.access = t -> t;
    }

    /** Every ticket saved passes the access rules, so a sensitive case is restricted from the moment it exists. */
    @org.springframework.beans.factory.annotation.Autowired
    public TicketService(IncidentIndex index, AccessPolicy access) {
        this.index = index;
        this.access = access::apply;
    }

    private int save(List<Ticket> tickets) {
        return index.upsert(tickets.stream().map(access).toList());
    }

    /** Saves one ticket and returns it as stored, with its access worked out. */
    private Ticket saveOne(Ticket t) {
        Ticket stored = access.apply(t);
        index.upsert(List.of(stored));
        return stored;
    }

    /** A person's choice of who may see a ticket. Rules never change it afterwards. */
    public Ticket setAccess(String number, boolean restricted, List<String> groups, String by) {
        Ticket t = require(number);
        List<String> g = groups == null ? List.of() : groups.stream().filter(x -> x != null && !x.isBlank()).map(String::trim).distinct().toList();
        if (restricted && g.isEmpty()) {
            throw new IllegalArgumentException("Choose at least one group to share a restricted ticket with.");
        }
        Ticket next = t.withAccess(restricted ? new Ticket.Access(true, g, List.of("Set by " + by), true)
                : new Ticket.Access(false, List.of(), List.of("Made public by " + by), true));
        index.upsert(List.of(next));
        return next;
    }

    /** Runs the current rules over every ticket a person hasn't set by hand. Returns how many are restricted. */
    public int reapplyAccess() {
        List<Ticket> all = index.all();
        List<Ticket> changed = all.stream().filter(t -> !t.access().manual()).filter(t -> !access.apply(t).equals(t)).toList();
        if (!changed.isEmpty()) {
            save(changed);
        }
        return (int) index.all().stream().filter(t -> t.access().restricted()).count();
    }

    void setClock(Supplier<Instant> clock) {
        this.clock = clock;
    }

    public record NewTicket(@NotBlank @Size(max = 1000) String shortDescription,
                            @Size(max = 20000) String description,
                            @NotBlank String category,
                            @Size(max = 200) String requester,
                            @Size(max = 200) String product,
                            @Size(max = 200) String location,
                            @Size(max = 100) String subCategory,
                            @Size(max = 20) String priority) {

        public NewTicket(String shortDescription, String description, String category, String requester, String product,
                         String location) {
            this(shortDescription, description, category, requester, product, location, null, null);
        }
    }

    public record Resolution(@NotBlank @Size(max = 20000) String resolution,
                             @Size(max = 200) String assignmentGroup) {}

    public record ImportReport(int rows, int imported, int searchable, List<String> errors) {}

    public Ticket create(NewTicket req) {
        return create(req, null, null);
    }

    /**
     * @param requesterId the signed-in person filing it, which is what AI actions act on. The name and location
     *                    in the request are only display text.
     */
    public Ticket create(NewTicket req, String requesterId, String requesterName) {
        Ticket.Category category = Ticket.Category.parse(req.category());
        Ticket t = new Ticket(index.nextNumber(category), category, Ticket.State.NEW, req.shortDescription().trim(),
                blankToNull(req.description()), null, null, blankToNull(req.product()), blankToNull(req.location()),
                requesterName != null ? requesterName : blankToNull(req.requester()), clock.get(), null,
                blankToNull(req.subCategory()), Ticket.Priority.parse(req.priority()), requesterId, null);
        return saveOne(t);
    }

    public Ticket assign(String number, Ticket.State state, String group, String assignee) {
        Ticket t = require(number);
        Ticket next = t.withAssignment(state, group, assignee);
        return saveOne(next);
    }

    public Ticket setTriage(String number, String subCategory, Ticket.Priority priority) {
        Ticket t = require(number);
        Ticket next = t.withTriage(subCategory, priority);
        return saveOne(next);
    }

    /** Resolves on behalf of whoever did the work, keeping them as the assignee. */
    public Ticket resolveAs(String number, String resolution, String group, String assignee) {
        Ticket t = require(number);
        Ticket done = t.withOutcome(Ticket.State.RESOLVED, resolution.trim(), group, clock.get())
                .withAssignment(Ticket.State.RESOLVED, group, assignee);
        return saveOne(done);
    }

    private Ticket require(String number) {
        Ticket t = index.get(number);
        if (t == null) {
            throw new IllegalArgumentException("Ticket " + number + " doesn't exist.");
        }
        return t;
    }

    /** Marks a ticket resolved. From then on it is a past incident that future tickets can learn from. */
    public Ticket resolve(String number, Resolution req) {
        Ticket t = index.get(number);
        if (t == null) {
            throw new IllegalArgumentException("Ticket " + number + " doesn't exist.");
        }
        Ticket done = t.withOutcome(Ticket.State.RESOLVED, req.resolution().trim(),
                // Either may be missing: a new ticket has no group, and the form's group field is optional.
                blankToNull(req.assignmentGroup()) != null ? blankToNull(req.assignmentGroup()) : t.assignmentGroup(),
                clock.get());
        return saveOne(done);
    }

    /**
     * The requester no longer needs help. An open ticket closes without a resolution, so it never becomes a searchable
     * past incident; a resolved one keeps its resolution.
     */
    public Ticket closeByRequester(String number) {
        Ticket t = require(number);
        if (t.state() == Ticket.State.CLOSED) {
            throw new IllegalArgumentException("Ticket " + number + " is already closed.");
        }
        boolean resolved = t.state() == Ticket.State.RESOLVED;
        return saveOne(t.withOutcome(Ticket.State.CLOSED, resolved ? t.resolution() : null, t.assignmentGroup(),
                resolved && t.resolvedAt() != null ? t.resolvedAt() : clock.get()));
    }

    public Ticket reopen(String number) {
        Ticket t = index.get(number);
        if (t == null) {
            throw new IllegalArgumentException("Ticket " + number + " doesn't exist.");
        }
        Ticket open = t.withOutcome(Ticket.State.IN_PROGRESS, t.resolution(), t.assignmentGroup(), null);
        return saveOne(open);
    }

    public ImportReport importFile(String filename, String content, boolean replace) {
        if (replace) {
            index.wipe();
        }
        TicketImporter.Result r = TicketImporter.read(filename, content, index::nextNumber, clock.get());
        return write(r.tickets(), r.rows(), r.errors());
    }

    /**
     * Loads the bundled demo tickets. Their dates are shifted so the newest is two days old, which keeps the demo
     * meaningful whenever it runs: the older tickets describe tools and policies that later tickets replaced.
     */
    public ImportReport importSample(boolean replace) {
        String content;
        try (InputStream in = new ClassPathResource(SAMPLE).getInputStream()) {
            content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (replace) {
            index.wipe();
        }
        TicketImporter.Result r = TicketImporter.read(SAMPLE, content, index::nextNumber, clock.get());
        Duration shift = sampleShift(r.tickets(), clock.get());
        List<Ticket> shifted = new ArrayList<>();
        for (Ticket t : r.tickets()) {
            shifted.add(t.withDates(t.openedAt().plus(shift), t.resolvedAt() == null ? null : t.resolvedAt().plus(shift)));
        }
        return write(shifted, r.rows(), r.errors());
    }

    /** How far the sample's dates move so its newest ticket is two days old. Sample change events move with it. */
    static Duration sampleShift(List<Ticket> tickets, Instant now) {
        Instant newest = tickets.stream()
                .map(t -> t.resolvedAt() != null ? t.resolvedAt() : t.openedAt())
                .max(Instant::compareTo).orElse(now);
        return Duration.between(newest, now.minus(Duration.ofDays(2)));
    }

    /** The same shift, read from the bundled sample without importing it. */
    static Duration sampleShift(Instant now) {
        try (InputStream in = new ClassPathResource(SAMPLE).getInputStream()) {
            String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return sampleShift(TicketImporter.read(SAMPLE, content, c -> c.prefix + "0000000", now).tickets(), now);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private ImportReport write(List<Ticket> tickets, int rows, List<String> errors) {
        int written = save(tickets);
        int searchable = (int) tickets.stream().filter(Ticket::searchable).count();
        return new ImportReport(rows, written, searchable, errors);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
