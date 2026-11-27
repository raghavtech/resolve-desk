package com.resolvedesk.eval;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.incident.AccessPolicy;
import com.resolvedesk.incident.ChangeService;
import com.resolvedesk.incident.IncidentIndex;
import com.resolvedesk.incident.IncidentSearchService;
import com.resolvedesk.incident.KnowledgeIndex;
import com.resolvedesk.incident.KnowledgeService;
import com.resolvedesk.incident.QueryRewriter;
import com.resolvedesk.incident.ResolutionService;
import com.resolvedesk.incident.Ticket;
import com.resolvedesk.incident.TicketService;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.privacy.PiiRedactor;
import com.resolvedesk.rerank.CrossEncoderReranker;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * A throwaway copy of the pipeline over the bundled sample tickets, articles and change events, in its own
 * temporary folder. The
 * app's own tickets, articles and settings are never touched, and every run sees the same corpus. Ollama and the
 * reranker are the app's own, so the models being measured are the ones in use.
 */
final class Sandbox implements AutoCloseable {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    final Path dir;
    final SettingsService settings;
    final IncidentIndex incidents;
    final KnowledgeIndex knowledge;
    final ChangeService changes;
    final IncidentSearchService search;
    final ResolutionService resolution;
    final List<String> warnings = new ArrayList<>();

    private Sandbox(Path dir, AppSettings base, OllamaClient ollama, CrossEncoderReranker reranker, PiiRedactor redactor)
            throws IOException {
        this.dir = dir;
        this.settings = new SettingsService(dir.toString());
        settings.update(copy(base));
        this.incidents = new IncidentIndex(settings, ollama);
        this.knowledge = new KnowledgeIndex(settings, ollama);
        this.changes = new ChangeService(settings, incidents, knowledge);
        this.search = new IncidentSearchService(settings, incidents, knowledge, ollama, reranker,
                new CachingRewriter(ollama), changes, redactor);
        this.resolution = new ResolutionService(settings, search, ollama, reranker);
    }

    /** Builds the indexes. This embeds every sample ticket and article, so Ollama must be running. */
    static Sandbox open(AppSettings base, OllamaClient ollama, CrossEncoderReranker reranker, PiiRedactor redactor) {
        Path dir = null;
        try {
            dir = Files.createTempDirectory("resolvedesk-eval-");
            Sandbox s = new Sandbox(dir, base, ollama, reranker, redactor);
            try {
                TicketService.ImportReport t = new TicketService(s.incidents, new AccessPolicy(s.settings)).importSample(true);
                t.errors().forEach(e -> s.warnings.add("Sample tickets: " + e));
                KnowledgeService.ImportReport k = new KnowledgeService(s.settings, s.knowledge, s.incidents, s.search,
                        ollama).importSample();
                k.errors().forEach(e -> s.warnings.add("Sample articles: " + e));
                ChangeService.ImportReport c = s.changes.importSample();
                c.errors().forEach(e -> s.warnings.add("Sample changes: " + e));
            } catch (RuntimeException e) {
                s.close();
                throw e;
            }
            return s;
        } catch (IOException e) {
            delete(dir);
            throw new UncheckedIOException("Could not create the evaluation sandbox", e);
        }
    }

    /** Switches the sandbox to these settings for the next searches. The indexes stay as they are. */
    void apply(AppSettings variant) {
        settings.update(copy(variant));
    }

    static AppSettings copy(AppSettings s) {
        return JSON.readValue(JSON.writeValueAsString(s), AppSettings.class);
    }

    @Override
    public void close() {
        incidents.close();
        knowledge.close();
        delete(dir);
    }

    private static void delete(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // A leftover temp file is harmless.
                }
            });
        } catch (IOException ignored) {
            // Same.
        }
    }

    /**
     * Rewrites each ticket once per run, at the full query and expansion counts, and hands out the parts each
     * request asks for. That keeps the rewrites identical across variants, so an ablation's delta comes only from
     * the stage it switched, and costs one model call per ticket instead of one per variant.
     */
    static final class CachingRewriter extends QueryRewriter {
        private final Map<String, Rewrite> cache = new ConcurrentHashMap<>();

        CachingRewriter(OllamaClient ollama) {
            super(ollama);
        }

        @Override
        public Rewrite rewrite(Ticket.Category category, String shortDescription, String description, int queries,
                               int expansions, AppSettings cfg) {
            String key = category + "\u0000" + shortDescription + "\u0000" + Objects.toString(description, "");
            Rewrite full = cache.computeIfAbsent(key, k -> super.rewrite(category, shortDescription, description,
                    Math.max(queries, cfg.incidents.rewriteCount), Math.max(expansions, cfg.incidents.maxExpansionTerms), cfg));
            return new Rewrite(Metrics.top(full.queries(), queries), Metrics.top(full.expansions(), expansions));
        }
    }
}
