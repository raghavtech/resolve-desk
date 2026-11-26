package com.resolvedesk.agent;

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
import java.util.regex.Pattern;

/** Every run's trace per ticket, oldest first, in {@code agent-trace/<ticket>.json}. */
@Component
public class AgentTraceStore {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    /** Older runs are dropped past this, so a ticket that bounces around can't grow without bound. */
    private static final int MAX_RUNS = 20;

    private final Path dir;
    private final Map<String, List<AgentTrace>> cache = new ConcurrentHashMap<>();

    public AgentTraceStore(SettingsService settings) throws IOException {
        dir = settings.dataDir().resolve("agent-trace");
        Files.createDirectories(dir);
    }

    public synchronized void start(String ticket, String runId, String trigger, Instant at) {
        List<AgentTrace> traces = load(ticket);
        if (traces.stream().anyMatch(t -> t.runId.equals(runId))) {
            return;
        }
        AgentTrace t = new AgentTrace();
        t.runId = runId;
        t.ticket = ticket;
        t.trigger = trigger;
        t.startedAt = at;
        traces.add(t);
        while (traces.size() > MAX_RUNS) {
            traces.remove(0);
        }
        write(ticket, traces);
    }

    public synchronized void append(String ticket, String runId, AgentTrace.Kind kind, String stage, String title,
                                    String summary, Instant at, long millis, Map<String, Object> data) {
        List<AgentTrace> traces = load(ticket);
        AgentTrace t = traces.stream().filter(x -> x.runId.equals(runId)).findFirst().orElse(null);
        if (t == null) {
            start(ticket, runId, null, at);
            t = traces.stream().filter(x -> x.runId.equals(runId)).findFirst().orElseThrow();
        }
        t.entries.add(new AgentTrace.Entry(t.entries.size() + 1, stage, kind, title, summary, at, millis, data));
        write(ticket, traces);
    }

    /** Newest run first, as copies. */
    public synchronized List<AgentTrace> traces(String ticket) {
        List<AgentTrace> out = JSON.readValue(JSON.writeValueAsString(load(ticket)), new TypeReference<List<AgentTrace>>() {});
        java.util.Collections.reverse(out);
        return out;
    }

    public synchronized void deleteAll() {
        cache.clear();
        try (var files = Files.list(dir)) {
            for (Path p : files.toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private List<AgentTrace> load(String ticket) {
        return cache.computeIfAbsent(ticket, k -> {
            Path f = file(k);
            if (!Files.exists(f)) {
                return new ArrayList<>();
            }
            try {
                return new ArrayList<>(JSON.readValue(f.toFile(), new TypeReference<List<AgentTrace>>() {}));
            } catch (RuntimeException e) {
                return new ArrayList<>();
            }
        });
    }

    private void write(String ticket, List<AgentTrace> traces) {
        Path f = file(ticket);
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, JSON.writeValueAsString(traces));
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path file(String ticket) {
        if (!SAFE.matcher(ticket).matches()) {
            throw new IllegalArgumentException("Bad ticket number: " + ticket);
        }
        return dir.resolve(ticket + ".json");
    }
}
