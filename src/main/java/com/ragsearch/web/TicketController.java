package com.ragsearch.web;

import com.ragsearch.incident.IncidentIndex;
import com.ragsearch.incident.IncidentQuery;
import com.ragsearch.incident.IncidentSearchResult;
import com.ragsearch.incident.IncidentSearchService;
import com.ragsearch.incident.ResolutionService;
import com.ragsearch.incident.Ticket;
import com.ragsearch.incident.TicketService;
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
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "resolve");
        t.setDaemon(true);
        return t;
    });

    public TicketController(IncidentIndex index, TicketService tickets, IncidentSearchService search, ResolutionService resolution) {
        this.index = index;
        this.tickets = tickets;
        this.search = search;
        this.resolution = resolution;
    }

    @GetMapping
    public IncidentIndex.Page list(@RequestParam(required = false) String category,
                                   @RequestParam(required = false) String state,
                                   @RequestParam(defaultValue = "0") int offset,
                                   @RequestParam(defaultValue = "50") int limit) {
        return index.list(category == null || category.isBlank() ? null : Ticket.Category.parse(category),
                state == null || state.isBlank() ? null : Ticket.State.valueOf(state),
                Math.max(0, offset), Math.max(1, Math.min(limit, 500)));
    }

    @GetMapping("/stats")
    public IncidentIndex.Stats stats() {
        return index.stats();
    }

    @GetMapping("/{number}")
    public Ticket get(@PathVariable String number) {
        Ticket t = index.get(number);
        if (t == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ticket " + number + " doesn't exist.");
        }
        return t;
    }

    @PostMapping
    public Ticket create(@Valid @RequestBody TicketService.NewTicket req) {
        return tickets.create(req);
    }

    @PostMapping("/{number}/resolve")
    public Ticket resolve(@PathVariable String number, @Valid @RequestBody TicketService.Resolution req) {
        return tickets.resolve(number, req);
    }

    @PostMapping("/{number}/reopen")
    public Ticket reopen(@PathVariable String number) {
        return tickets.reopen(number);
    }

    @PostMapping("/import")
    public TicketService.ImportReport importFile(@RequestParam("file") MultipartFile file,
                                                 @RequestParam(defaultValue = "false") boolean replace) throws IOException {
        return tickets.importFile(file.getOriginalFilename(), new String(file.getBytes(), StandardCharsets.UTF_8), replace);
    }

    @PostMapping("/import/sample")
    public TicketService.ImportReport importSample(@RequestParam(defaultValue = "true") boolean replace) {
        return tickets.importSample(replace);
    }

    @DeleteMapping
    public Map<String, Boolean> deleteAll() {
        index.wipe();
        return Map.of("deleted", true);
    }

    /** Ranked similar incidents only, without generating steps. */
    @PostMapping("/similar")
    public IncidentSearchResult similar(@Valid @RequestBody IncidentQuery q) {
        return search.search(q);
    }

    /** Streams "sources", "token" and "done" events, like /api/ask. */
    @PostMapping(value = "/suggest", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter suggest(@Valid @RequestBody IncidentQuery q) {
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean cancelled = new AtomicBoolean();
        emitter.onCompletion(() -> cancelled.set(true));
        emitter.onError(e -> cancelled.set(true));
        emitter.onTimeout(() -> cancelled.set(true));
        pool.submit(() -> {
            try {
                resolution.resolve(q, (name, data) -> send(emitter, name, data, cancelled), cancelled::get);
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
