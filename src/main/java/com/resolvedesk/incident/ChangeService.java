package com.resolvedesk.incident;

import com.resolvedesk.config.SettingsService;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Change events, kept in {@code changes.json} in the data folder. There are few of them and search reads them on
 * every query, so they live in memory and each edit rewrites the file atomically.
 */
@Service
public class ChangeService {
    static final String SAMPLE = "incidents/sample-changes.json";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_TERMS = 20;

    private final Path file;
    private final IncidentIndex incidents;
    private final KnowledgeIndex knowledge;
    private volatile List<ChangeEvent> changes;
    private Supplier<Instant> clock = Instant::now;

    public ChangeService(SettingsService settings, IncidentIndex incidents, KnowledgeIndex knowledge) {
        this.file = settings.dataDir().resolve("changes.json");
        this.incidents = incidents;
        this.knowledge = knowledge;
        this.changes = load();
    }

    void setClock(Supplier<Instant> clock) {
        this.clock = clock;
    }

    /**
     * @param effectiveAt an ISO date ("2026-03-01") or date-time
     * @param terms       optional; a record must mention one of them to be affected
     */
    public record Input(String effectiveAt, String title, String description, String product, String location,
                        List<String> terms) {}

    /** A change with how many resolved incidents and published articles it marks as outdated right now. */
    public record Listed(ChangeEvent change, int incidents, int articles) {}

    /** A usable article that was last updated before a change that applies to it. */
    public record StaleArticle(String number, String title, String product, Instant updatedAt, ChangeEvent change) {}

    public record ImportReport(int imported, List<String> errors) {}

    /** Every change, newest first. */
    public List<ChangeEvent> all() {
        return changes;
    }

    public List<Listed> listWithImpact() {
        List<Ticket> resolved = incidents.all().stream().filter(Ticket::searchable).toList();
        List<Article> usable = usableArticles();
        return changes.stream().map(c -> new Listed(c, (int) resolved.stream().filter(c::outdates).count(),
                (int) usable.stream().filter(c::outdates).count())).toList();
    }

    public List<StaleArticle> staleArticles() {
        List<StaleArticle> out = new ArrayList<>();
        for (Article a : usableArticles()) {
            ChangeEvent c = ChangeEvent.first(changes, ch -> ch.outdates(a));
            if (c != null) {
                out.add(new StaleArticle(a.number(), a.title(), a.product(), a.updatedAt(), c));
            }
        }
        return out;
    }

    private List<Article> usableArticles() {
        Instant now = clock.get();
        List<Article> out = new ArrayList<>();
        for (Article a : knowledge.list(null, Article.State.PUBLISHED, 0, 10_000).articles()) {
            if (a.active() && (a.validTo() == null || a.validTo().isAfter(now))) {
                out.add(a);
            }
        }
        return out;
    }

    public synchronized ChangeEvent create(Input in, String createdBy) {
        ChangeEvent c = build(UUID.randomUUID().toString(), in, clock.get(), createdBy);
        List<ChangeEvent> next = new ArrayList<>(changes);
        next.add(c);
        save(next);
        return c;
    }

    public synchronized ChangeEvent update(String id, Input in) {
        ChangeEvent old = find(id);
        ChangeEvent c = build(id, in, old.createdAt(), old.createdBy());
        List<ChangeEvent> next = new ArrayList<>(changes);
        next.replaceAll(x -> x.id().equals(id) ? c : x);
        save(next);
        return c;
    }

    public synchronized void delete(String id) {
        find(id);
        save(changes.stream().filter(c -> !c.id().equals(id)).toList());
    }

    public synchronized void wipe() {
        save(List.of());
    }

    public ChangeEvent find(String id) {
        return changes.stream().filter(c -> c.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No change " + id + "."));
    }

    /**
     * Replaces the changes with the bundled demo ones, dated to line up with the sample tickets: each one falls
     * between the old fixes it outdates and the newer tickets that describe the new way.
     */
    public synchronized ImportReport importSample() {
        List<Map<String, Object>> rows;
        try (InputStream in = new ClassPathResource(SAMPLE).getInputStream()) {
            rows = JSON.readValue(in, new TypeReference<>() {});
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Instant now = clock.get();
        Duration shift = TicketService.sampleShift(now);
        List<ChangeEvent> next = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> r = rows.get(i);
            try {
                @SuppressWarnings("unchecked")
                List<String> terms = (List<String>) r.get("terms");
                ChangeEvent c = build("sample-" + (i + 1), new Input((String) r.get("effectiveAt"), (String) r.get("title"),
                        (String) r.get("description"), (String) r.get("product"), (String) r.get("location"), terms),
                        now, "Sample data");
                next.add(new ChangeEvent(c.id(), c.effectiveAt().plus(shift), c.title(), c.description(), c.product(),
                        c.location(), c.terms(), now, c.createdBy()));
            } catch (RuntimeException e) {
                errors.add("Row " + (i + 1) + ": " + e.getMessage());
            }
        }
        save(next);
        return new ImportReport(next.size(), errors);
    }

    static ChangeEvent build(String id, Input in, Instant createdAt, String createdBy) {
        String title = trim(in.title());
        if (title == null) {
            throw new IllegalArgumentException("A change needs a title.");
        }
        Instant at = TicketImporter.date(in.effectiveAt());
        if (at == null) {
            throw new IllegalArgumentException("A change needs a date it took effect, like 2026-03-01.");
        }
        List<String> terms = new ArrayList<>();
        for (String t : in.terms() == null ? List.<String>of() : in.terms()) {
            String v = trim(t);
            if (v != null && terms.stream().noneMatch(v::equalsIgnoreCase) && terms.size() < MAX_TERMS) {
                terms.add(v);
            }
        }
        String product = trim(in.product());
        if (product == null && terms.isEmpty()) {
            throw new IllegalArgumentException("Give the change a product or some terms, so it doesn't mark every incident as outdated.");
        }
        return new ChangeEvent(id, at, clip(title, 200), clip(trim(in.description()), 2000), product,
                trim(in.location()), terms, createdAt, createdBy);
    }

    private static String trim(String s) {
        return s == null || s.isBlank() ? null : s.trim().replaceAll("\\s+", " ");
    }

    private static String clip(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private List<ChangeEvent> load() {
        if (!Files.exists(file)) {
            return List.of();
        }
        try {
            return sorted(JSON.readValue(file.toFile(), new TypeReference<List<ChangeEvent>>() {}));
        } catch (RuntimeException e) {
            throw new IllegalStateException("Could not read " + file + ": " + e.getMessage(), e);
        }
    }

    private void save(List<ChangeEvent> next) {
        List<ChangeEvent> s = sorted(next);
        Path tmp = file.resolveSibling("changes.json.tmp");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(tmp, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(s));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save " + file, e);
        }
        changes = s;
    }

    private static List<ChangeEvent> sorted(List<ChangeEvent> list) {
        return list.stream().sorted(Comparator.comparing(ChangeEvent::effectiveAt).reversed()
                .thenComparing(c -> c.title().toLowerCase(Locale.ROOT))).toList();
    }
}
