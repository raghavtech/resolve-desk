package com.resolvedesk.incident;

import com.resolvedesk.config.SettingsService;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Files added to a ticket, such as logs and screenshots. Each is stored under a random id, never under the name it was
 * uploaded with, and an index per ticket records the name, size and who added it. Like the journal, attachments live
 * apart from the search index, so they never become searchable text.
 */
@Component
public class TicketAttachments {
    public static final long MAX_BYTES = 10L * 1024 * 1024;
    public static final int MAX_PER_TICKET = 25;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern ID = Pattern.compile("[0-9a-f]{24}");
    private static final Set<String> TEXT = Set.of("log", "txt", "json", "csv", "xml", "yaml", "yml", "out", "err",
            "ini", "conf", "cfg", "md", "trace");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** What a journal entry and the API show about a file. */
    public record Attachment(String id, String name, long size, String contentType) {}

    /** The stored record, with who added it and whether only staff may see it. */
    public record Stored(String id, String ticket, String name, long size, String contentType, String uploadedBy,
                         TicketJournal.Kind kind, Instant at) {
        public Attachment view() {
            return new Attachment(id, name, size, contentType);
        }
    }

    private final Path dir;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public TicketAttachments(SettingsService settings) throws IOException {
        dir = settings.dataDir().resolve("attachments");
        Files.createDirectories(dir);
    }

    public Stored save(String ticket, String originalName, String contentType, byte[] bytes, TicketJournal.Kind kind,
                       String uploadedBy) {
        if (bytes.length == 0) {
            throw new IllegalArgumentException("\"" + cleanName(originalName) + "\" is empty.");
        }
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("\"" + cleanName(originalName) + "\" is larger than " + (MAX_BYTES >> 20) + " MB.");
        }
        synchronized (lock(ticket)) {
            List<Stored> all = new ArrayList<>(read(ticket));
            if (all.size() >= MAX_PER_TICKET) {
                throw new IllegalArgumentException("A ticket can have at most " + MAX_PER_TICKET + " files.");
            }
            byte[] raw = new byte[12];
            RANDOM.nextBytes(raw);
            String id = HexFormat.of().formatHex(raw);
            Stored s = new Stored(id, ticket, cleanName(originalName),
                    bytes.length, contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType,
                    uploadedBy, kind, Instant.now());
            try {
                Path folder = folder(ticket);
                Files.createDirectories(folder);
                Files.write(folder.resolve(id), bytes);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            all.add(s);
            write(ticket, all);
            return s;
        }
    }

    public List<Stored> list(String ticket) {
        synchronized (lock(ticket)) {
            return read(ticket);
        }
    }

    /** The stored record, or null. */
    public Stored get(String ticket, String id) {
        if (id == null || !ID.matcher(id).matches()) {
            return null;
        }
        return list(ticket).stream().filter(s -> s.id().equals(id)).findFirst().orElse(null);
    }

    public byte[] bytes(Stored s) {
        try {
            return Files.readAllBytes(folder(s.ticket()).resolve(s.id()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The end of a text file such as a log, where the error usually is; null for anything that isn't UTF-8 text.
     */
    public String textTail(Stored s, int maxChars) {
        String ext = s.name().contains(".") ? s.name().substring(s.name().lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        if (!TEXT.contains(ext) && !s.contentType().startsWith("text/")) {
            return null;
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes(s))).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
        return text.length() <= maxChars ? text : "…" + text.substring(text.length() - maxChars);
    }

    public void deleteAll() {
        try (var tickets = Files.list(dir)) {
            for (Path t : tickets.toList()) {
                try (var files = Files.list(t)) {
                    for (Path f : files.toList()) {
                        Files.deleteIfExists(f);
                    }
                }
                Files.deleteIfExists(t);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The file name without any folder, control characters or path tricks, at most 120 characters. */
    static String cleanName(String name) {
        String n = name == null ? "" : name.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}\"<>|:*?]", "").strip();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) {
            n = "file";
        }
        return n.length() <= 120 ? n : n.substring(n.length() - 120);
    }

    private Object lock(String ticket) {
        return locks.computeIfAbsent(ticket, k -> new Object());
    }

    private Path folder(String ticket) {
        if (!SAFE.matcher(ticket).matches()) {
            throw new IllegalArgumentException("Bad ticket number: " + ticket);
        }
        return dir.resolve(ticket);
    }

    private List<Stored> read(String ticket) {
        Path f = folder(ticket).resolve("index.json");
        if (!Files.exists(f)) {
            return List.of();
        }
        return JSON.readValue(f.toFile(), new TypeReference<List<Stored>>() {});
    }

    private void write(String ticket, List<Stored> all) {
        Path f = folder(ticket).resolve("index.json");
        Path tmp = f.resolveSibling("index.json.tmp");
        try {
            Files.writeString(tmp, JSON.writeValueAsString(all));
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
