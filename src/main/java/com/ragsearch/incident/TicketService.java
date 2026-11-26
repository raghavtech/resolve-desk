package com.ragsearch.incident;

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
    private Supplier<Instant> clock = Instant::now;

    public TicketService(IncidentIndex index) {
        this.index = index;
    }

    void setClock(Supplier<Instant> clock) {
        this.clock = clock;
    }

    public record NewTicket(@NotBlank @Size(max = 1000) String shortDescription,
                            @Size(max = 20000) String description,
                            @NotBlank String category,
                            @Size(max = 200) String requester,
                            @Size(max = 200) String product,
                            @Size(max = 200) String location) {}

    public record Resolution(@NotBlank @Size(max = 20000) String resolution,
                             @Size(max = 200) String assignmentGroup) {}

    public record ImportReport(int rows, int imported, int searchable, List<String> errors) {}

    public Ticket create(NewTicket req) {
        Ticket.Category category = Ticket.Category.parse(req.category());
        Ticket t = new Ticket(index.nextNumber(category), category, Ticket.State.NEW, req.shortDescription().trim(),
                blankToNull(req.description()), null, null, blankToNull(req.product()), blankToNull(req.location()),
                blankToNull(req.requester()), clock.get(), null);
        index.upsert(List.of(t));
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
        index.upsert(List.of(done));
        return done;
    }

    public Ticket reopen(String number) {
        Ticket t = index.get(number);
        if (t == null) {
            throw new IllegalArgumentException("Ticket " + number + " doesn't exist.");
        }
        Ticket open = t.withOutcome(Ticket.State.IN_PROGRESS, t.resolution(), t.assignmentGroup(), null);
        index.upsert(List.of(open));
        return open;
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
        Instant newest = r.tickets().stream()
                .map(t -> t.resolvedAt() != null ? t.resolvedAt() : t.openedAt())
                .max(Instant::compareTo).orElse(clock.get());
        Duration shift = Duration.between(newest, clock.get().minus(Duration.ofDays(2)));
        List<Ticket> shifted = new ArrayList<>();
        for (Ticket t : r.tickets()) {
            shifted.add(t.withDates(t.openedAt().plus(shift), t.resolvedAt() == null ? null : t.resolvedAt().plus(shift)));
        }
        return write(shifted, r.rows(), r.errors());
    }

    private ImportReport write(List<Ticket> tickets, int rows, List<String> errors) {
        int written = index.upsert(tickets);
        int searchable = (int) tickets.stream().filter(Ticket::searchable).count();
        return new ImportReport(rows, written, searchable, errors);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
