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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Every run per ticket, oldest first, in {@code agent/<ticket>.json}. Cached in memory for the dashboard. */
@Component
public class AgentRunStore {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final Path dir;
    private final Map<String, List<AgentRun>> cache = new ConcurrentHashMap<>();

    public AgentRunStore(SettingsService settings) throws IOException {
        dir = settings.dataDir().resolve("agent");
        Files.createDirectories(dir);
        try (var files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".json")).toList()) {
                try {
                    List<AgentRun> runs = JSON.readValue(f.toFile(), new TypeReference<List<AgentRun>>() {});
                    if (!runs.isEmpty()) {
                        cache.put(runs.get(0).ticket, new ArrayList<>(runs));
                    }
                } catch (RuntimeException e) {
                    // A file from an older version that no longer parses is skipped rather than blocking startup.
                }
            }
        }
    }

    /**
     * Stores a snapshot. The worker keeps changing its own copy, so readers never see a run mid-update and never
     * serialize a list while it is being appended to.
     */
    public synchronized void save(AgentRun live) {
        AgentRun run = JSON.readValue(JSON.writeValueAsString(live), AgentRun.class);
        List<AgentRun> runs = cache.computeIfAbsent(run.ticket, k -> new ArrayList<>());
        runs.removeIf(r -> r.id.equals(run.id));
        runs.add(run);
        Path f = file(run.ticket);
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, JSON.writeValueAsString(runs));
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public synchronized List<AgentRun> runs(String ticket) {
        return List.copyOf(cache.getOrDefault(ticket, List.of()));
    }

    /** A copy the caller may change and save back. */
    public synchronized AgentRun latest(String ticket) {
        List<AgentRun> runs = cache.get(ticket);
        return runs == null || runs.isEmpty() ? null
                : JSON.readValue(JSON.writeValueAsString(runs.get(runs.size() - 1)), AgentRun.class);
    }

    /** The latest run of every ticket. */
    public synchronized List<AgentRun> latestAll() {
        List<AgentRun> out = new ArrayList<>();
        cache.values().forEach(r -> {
            if (!r.isEmpty()) {
                out.add(r.get(r.size() - 1));
            }
        });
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

    private Path file(String ticket) {
        if (!SAFE.matcher(ticket).matches()) {
            throw new IllegalArgumentException("Bad ticket number: " + ticket);
        }
        return dir.resolve(ticket + ".json");
    }
}
