package com.resolvedesk.incident;

import com.resolvedesk.config.SettingsService;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The conversation on a ticket. Comments are visible to the requester: questions, resolution steps, replies.
 * Work notes are for support staff only: the problem interpretation on a hand-off, what was tried, internal notes.
 * Stored as one JSON file per ticket, apart from the search index, so notes never become searchable text.
 */
@Component
public class TicketJournal {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final AtomicLong SEQ = new AtomicLong();

    public enum Kind { COMMENT, WORK_NOTE }

    /**
     * @param authorRole EMPLOYEE, AGENT, ADMIN or AI
     * @param tag         what the entry is for, like "question", "resolution", "handoff" or "approval", or null
     * @param attachments files added with the entry; null in entries written before attachments existed
     */
    public record Entry(String id, String ticket, Kind kind, String authorId, String authorName, String authorRole,
                        String text, String tag, Instant at, List<TicketAttachments.Attachment> attachments) {}

    private final Path dir;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    private Supplier<Instant> clock = Instant::now;

    public TicketJournal(SettingsService settings) throws IOException {
        dir = settings.dataDir().resolve("journal");
        Files.createDirectories(dir);
    }

    void setClock(Supplier<Instant> clock) {
        this.clock = clock;
    }

    public Entry add(String ticket, Kind kind, String authorId, String authorName, String authorRole, String text, String tag) {
        return add(ticket, kind, authorId, authorName, authorRole, text, tag, List.of());
    }

    /** An entry with files. The text may be empty when there are files. */
    public Entry add(String ticket, Kind kind, String authorId, String authorName, String authorRole, String text, String tag,
                     List<TicketAttachments.Attachment> attachments) {
        if ((text == null || text.isBlank()) && attachments.isEmpty()) {
            throw new IllegalArgumentException("The note is empty.");
        }
        Entry e = new Entry(clock.get().toEpochMilli() + "-" + SEQ.incrementAndGet(), ticket, kind, authorId, authorName,
                authorRole, text == null ? "" : text.strip(), tag, clock.get(), List.copyOf(attachments));
        synchronized (lock(ticket)) {
            List<Entry> all = new ArrayList<>(read(ticket));
            all.add(e);
            write(ticket, all);
        }
        return e;
    }

    /** Oldest first. Without staff access, work notes are left out. */
    public List<Entry> list(String ticket, boolean includeWorkNotes) {
        synchronized (lock(ticket)) {
            return read(ticket).stream().filter(e -> includeWorkNotes || e.kind() == Kind.COMMENT).toList();
        }
    }

    public void deleteAll() {
        try (var files = Files.list(dir)) {
            for (Path p : files.toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Object lock(String ticket) {
        return locks.computeIfAbsent(ticket, k -> new Object());
    }

    private Path file(String ticket) {
        if (!SAFE.matcher(ticket).matches()) {
            throw new IllegalArgumentException("Bad ticket number: " + ticket);
        }
        return dir.resolve(ticket + ".json");
    }

    private List<Entry> read(String ticket) {
        Path f = file(ticket);
        if (!Files.exists(f)) {
            return List.of();
        }
        return JSON.readValue(f.toFile(), new TypeReference<List<Entry>>() {});
    }

    private void write(String ticket, List<Entry> entries) {
        Path f = file(ticket);
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, JSON.writeValueAsString(entries));
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
