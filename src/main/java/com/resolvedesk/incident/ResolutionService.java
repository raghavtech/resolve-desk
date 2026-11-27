package com.resolvedesk.incident;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.rerank.CrossEncoderReranker;
import com.resolvedesk.search.SearchResult;
import org.springframework.stereotype.Service;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Retrieves similar incidents, compresses them into a prompt, then streams resolution steps. */
@Service
public class ResolutionService {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(articles|incidents|ticket)}");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);
    /** What the model is told to reply when nothing matches, and what is sent when nothing was retrieved. */
    public static final String NO_MATCH = "No knowledge article or similar resolved incident was found. This ticket needs an agent.";

    private final SettingsService settings;
    private final IncidentSearchService search;
    private final OllamaClient ollama;
    private final CrossEncoderReranker reranker;

    public ResolutionService(SettingsService settings, IncidentSearchService search, OllamaClient ollama,
                             CrossEncoderReranker reranker) {
        this.settings = settings;
        this.search = search;
        this.ollama = ollama;
        this.reranker = reranker;
    }

    /**
     * Retrieval and context building, without generation: what the prompt would contain. The AI specialist's
     * explorer plans from this, and {@link #resolve} streams an answer from it.
     *
     * @param result     the search result, with the article priority and compression stages added to its trace
     * @param ticket     the ticket as the prompt shows it
     * @param articles   the article section of the prompt, or "(none)"
     * @param incidents  the incident section of the prompt
     */
    public record Prepared(IncidentSearchResult result, String ticket, String articles, String incidents,
                           List<String> usedIncidents, List<String> usedArticles, Map<String, List<String>> sameFix,
                           Map<String, String> supersededBy, List<String> heldBack, String context, int contextChars,
                           int contextCharsBefore, boolean contextTrimmed) {

        public boolean empty() {
            return usedIncidents.isEmpty() && usedArticles.isEmpty();
        }

        /** Every incident and article number retrieved, for checking citations. */
        public List<String> known() {
            List<String> out = new ArrayList<>();
            result.hits().forEach(h -> out.add(h.number()));
            result.articles().forEach(a -> out.add(a.number()));
            return out;
        }
    }

    /** The search service, whose privacy masking callers reuse for what they write to requesters. */
    public IncidentSearchService search() {
        return search;
    }

    /** As someone with no special access: public tickets only. */
    public Prepared prepare(IncidentQuery q) {
        return prepare(q, Viewer.PUBLIC);
    }

    /** @param viewer who will read what this produces; restricted cases they can't see never reach the prompt */
    public Prepared prepare(IncidentQuery q, Viewer viewer) {
        AppSettings cfg = settings.get();
        AppSettings.Incidents ic = cfg.incidents;
        IncidentSearchResult result = search.search(q, viewer);
        String ticket = "Category: " + (q.category() == null || q.category().isBlank() ? "Unknown" : q.category())
                + (q.product() == null || q.product().isBlank() ? "" : "\nProduct: " + q.product().trim())
                + (q.location() == null || q.location().isBlank() ? "" : "\nLocation: " + q.location().trim())
                + "\nShort description: " + q.shortDescription().trim()
                + (q.description() == null || q.description().isBlank() ? "" : "\nDescription: " + q.description().trim());

        ArticleContext articles = buildArticleContext(result.articles(), ic, cfg.knowledge);
        if (result.hits().isEmpty() && articles.used().isEmpty()) {
            return new Prepared(result, ticket, "(none)", "(none)", List.of(), List.of(), Map.of(), Map.of(), List.of(),
                    "", 0, 0, false);
        }

        String ticketText = q.description() == null || q.description().isBlank()
                ? q.shortDescription().trim() : q.shortDescription().trim() + "\n" + q.description().trim();
        long t = System.currentTimeMillis();
        ContextCompressor.SentenceScorer scorer = reranker.available(cfg.rerank)
                ? (query, sentences) -> reranker.score(query, sentences, cfg.rerank) : null;
        // A relevant published article is the current procedure, so it supersedes outdated incidents too.
        String coveringArticle = result.articles().stream()
                .filter(a -> a.relevance() >= ic.supersedeMinRelevance).map(IncidentSearchResult.ArticleHit::number)
                .findFirst().orElse(null);
        Priority priority = priority(cfg.knowledge, ic, result.knowledge(), articles);
        Context context = result.hits().isEmpty()
                ? new Context("", List.of(), Map.of(), Map.of(), false, 0, 0, 0)
                : buildContext(result.hits(), ticketText, ic, scorer, coveringArticle, priority.maxIncidents());
        List<String> heldBack = priority.applied() ? heldBack(result.hits(), context, ic) : List.of();
        // The compression stage joins the retrieval trace, so the UI shows the whole pipeline in one strip.
        List<SearchResult.Stage> trace = new ArrayList<>(result.trace());
        if (priority.applied()) {
            trace.add(new SearchResult.Stage("Article priority", priority.maxIncidents(), 0,
                    cfg.knowledge.priority.name().toLowerCase(Locale.ROOT).replace('_', ' ') + ": "
                            + result.knowledge().bestArticle() + " covers this, " + heldBack.size() + " incidents held back"));
        }
        if (ic.compressionEnabled) {
            trace.add(new SearchResult.Stage("Context compression", context.used().size(), System.currentTimeMillis() - t,
                    String.format(Locale.ROOT, "%,d → %,d chars, %d outdated superseded, %d duplicates merged, %d sentences dropped",
                            context.charsBefore(), context.text().length(), context.supersededBy().size(),
                            context.merged(), context.dropped())));
        }
        IncidentSearchResult withTrace = new IncidentSearchResult(result.hits(), result.articles(), result.knowledge(),
                result.queries(), result.expansions(), trace, result.warnings(), result.scoring(),
                result.totalMillis() + System.currentTimeMillis() - t);

        String incidentText = context.text().isEmpty() ? "(none)" : context.text();
        if (priority.applied() && context.text().isEmpty()) {
            // "(none)" here reads to a small model as "nothing was found", so say why the section is empty.
            incidentText = "(Not needed: " + result.knowledge().bestArticle() + " covers this problem. Follow its steps.)";
        } else if (priority.applied()) {
            // Said in the prompt itself, so the model treats the incident as a supplement, not a second procedure.
            incidentText = "(Supporting detail only. " + result.knowledge().bestArticle() + " covers this problem, so "
                    + "follow its steps and use this only to add a detail the article doesn't mention.)\n\n" + incidentText;
        }
        return new Prepared(withTrace, ticket, articles.text().isEmpty() ? "(none)" : articles.text(), incidentText,
                context.used(), articles.used(), context.sameFix(), context.supersededBy(), heldBack,
                (articles.text().isEmpty() ? "" : articles.text() + "\n\n") + context.text(), context.text().length(),
                context.charsBefore(), context.trimmed());
    }

    /** Emits "sources", then "token" events, then "done". */
    public void resolve(IncidentQuery q, Viewer viewer, BiConsumer<String, Object> emit, BooleanSupplier cancelled) {
        generate(prepare(q, viewer), emit, cancelled);
    }

    /** Streams an answer from context that was already prepared, so a caller that inspects it doesn't search twice. */
    public void generate(Prepared p, BiConsumer<String, Object> emit, BooleanSupplier cancelled) {
        AppSettings cfg = settings.get();
        AppSettings.Incidents ic = cfg.incidents;
        emit.accept("sources", p.result());
        if (p.empty()) {
            emit.accept("token", Map.of("t", NO_MATCH));
            emit.accept("done", Map.of("incidents", 0, "articles", 0, "used", List.of(), "usedArticles", List.of()));
            return;
        }
        String prompt = fill(ic.userTemplate, p.articles(), p.incidents(), p.ticket());

        long started = System.currentTimeMillis();
        StringBuilder answer = new StringBuilder();
        OllamaClient.ChatStats stats = ollama.chatStream(ic.systemPrompt, prompt, token -> {
            answer.append(token);
            emit.accept("token", Map.of("t", token));
        }, cancelled);

        Map<String, Object> done = new LinkedHashMap<>();
        done.put("model", cfg.generation.model);
        done.put("incidents", p.usedIncidents().size());
        done.put("used", p.usedIncidents());
        done.put("articles", p.usedArticles().size());
        done.put("usedArticles", p.usedArticles());
        done.put("sameFix", p.sameFix());
        done.put("articlePriority", cfg.knowledge.priority.name());
        done.put("heldBack", p.heldBack());
        done.put("supersededBy", p.supersededBy());
        done.put("unknownCitations", unknownCitations(answer.toString(), p.known()));
        done.put("context", p.context());
        done.put("contextChars", p.contextChars());
        done.put("contextCharsBefore", p.contextCharsBefore());
        done.put("contextTrimmed", p.contextTrimmed());
        done.put("totalMillis", System.currentTimeMillis() - started);
        if (stats != null) {
            done.put("promptTokens", stats.promptTokens());
            done.put("outputTokens", stats.outputTokens());
            done.put("evalMillis", stats.evalMillis());
            done.put("contextFull", stats.promptTokens() >= cfg.generation.numCtx);
        }
        if (!cancelled.getAsBoolean()) {
            emit.accept("done", done);
        }
    }

    /**
     * @param charsBefore what the same incidents take uncompressed, for the "saved" figure
     * @param sameFix     incidents merged into each entry because their fix was a near duplicate
     */
    record Context(String text, List<String> used, Map<String, List<String>> sameFix, Map<String, String> supersededBy,
                   boolean trimmed, int charsBefore, int merged, int dropped) {}

    /** Resolved before a change that applies to it, or older than the outdated-after age. */
    static boolean outdated(IncidentSearchResult.Hit h, AppSettings.Incidents cfg) {
        return h.change() != null || cfg.outdatedAfterDays > 0 && h.ageDays() > cfg.outdatedAfterDays;
    }

    private static final Pattern CITED = Pattern.compile("\\b[A-Z]{2,4}\\d{4,}\\b");

    /** Numbers in the answer that weren't among the retrieved incidents or articles: a sign the model made one up. */
    public static List<String> unknownCitations(String answer, List<String> known) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        Matcher m = CITED.matcher(answer);
        while (m.find()) {
            if (!known.contains(m.group())) {
                out.add(m.group());
            }
        }
        return new ArrayList<>(out);
    }

    record ArticleContext(String text, List<String> used) {}

    /** @param applied true when an article covers the issue and the priority setting limited the incidents */
    record Priority(boolean applied, int maxIncidents) {}

    /**
     * How many incidents go to the model. Article priority applies only when the covering article actually made it
     * into the prompt, so a setting can never leave the model with neither.
     */
    static Priority priority(AppSettings.Knowledge kc, AppSettings.Incidents ic, IncidentSearchResult.Coverage coverage,
                             ArticleContext articles) {
        boolean covering = coverage.covered() && articles.used().contains(coverage.bestArticle());
        if (!covering || kc.priority == AppSettings.ArticlePriority.BALANCED) {
            return new Priority(false, ic.contextIncidents);
        }
        int max = kc.priority == AppSettings.ArticlePriority.ARTICLES_ONLY ? 0 : Math.min(kc.supportingIncidents, ic.contextIncidents);
        return new Priority(true, max);
    }

    /** Relevant incidents that would have gone in without article priority, for the "held back" tag. */
    static List<String> heldBack(List<IncidentSearchResult.Hit> hits, Context context, AppSettings.Incidents ic) {
        java.util.Set<String> accounted = new java.util.HashSet<>(context.used());
        accounted.addAll(context.supersededBy().keySet());
        context.sameFix().values().forEach(accounted::addAll);
        List<String> out = new ArrayList<>();
        for (IncidentSearchResult.Hit h : hits.subList(0, Math.min(ic.contextIncidents, hits.size()))) {
            if (!accounted.contains(h.number()) && h.relevance() >= ic.contextMinRelevance) {
                out.add(h.number());
            }
        }
        return out;
    }

    /**
     * Relevant published articles, best first. Unlike incidents, the best article isn't forced in: an unrelated
     * procedure is worse than none. Articles are curated, so they go in whole, up to a length cap.
     */
    static ArticleContext buildArticleContext(List<IncidentSearchResult.ArticleHit> articles, AppSettings.Incidents ic,
                                              AppSettings.Knowledge kc) {
        StringBuilder out = new StringBuilder();
        List<String> used = new ArrayList<>();
        for (IncidentSearchResult.ArticleHit a : articles) {
            if (used.size() >= kc.contextArticles) {
                break;
            }
            if (a.relevance() < ic.contextMinRelevance) {
                continue;
            }
            String block = "[" + a.number() + "] Knowledge article, published, " + a.category() + ", updated "
                    + DAY.format(a.updatedAt()) + " (" + age(a.ageDays()) + ")"
                    + (a.product() == null ? "" : ", product " + a.product())
                    + (a.location() == null ? "" : ", location " + a.location())
                    + "\nTitle: " + a.title()
                    + (a.symptoms() == null ? "" : "\nApplies when: " + a.symptoms())
                    + (a.cause() == null ? "" : "\nCause: " + a.cause())
                    + "\nSteps:\n" + a.steps()
                    + (a.change() == null ? "" : "\n(This article was last updated before the change \""
                            + a.change().title() + "\" on " + DAY.format(a.change().effectiveAt())
                            + ". Prefer a current incident where they disagree.)");
            out.append(clip(block, kc.maxArticleChars)).append("\n\n");
            used.add(a.number());
        }
        return new ArticleContext(out.toString().trim(), used);
    }

    static Context buildContext(List<IncidentSearchResult.Hit> hits, String ticketText, AppSettings.Incidents cfg,
                                ContextCompressor.SentenceScorer scorer) {
        return buildContext(hits, ticketText, cfg, scorer, null);
    }

    static Context buildContext(List<IncidentSearchResult.Hit> hits, String ticketText, AppSettings.Incidents cfg,
                                ContextCompressor.SentenceScorer scorer, String coveringArticle) {
        return buildContext(hits, ticketText, cfg, scorer, coveringArticle, cfg.contextIncidents);
    }

    /**
     * @param coveringArticle a relevant published article, which supersedes outdated incidents, or null
     * @param maxIncidents    how many incidents may go in, which article priority can lower
     */
    static Context buildContext(List<IncidentSearchResult.Hit> hits, String ticketText, AppSettings.Incidents cfg,
                                ContextCompressor.SentenceScorer scorer, String coveringArticle, int maxIncidents) {
        if (maxIncidents <= 0) {
            return new Context("", List.of(), Map.of(), Map.of(), false, 0, 0, 0);
        }
        // The best incident always goes in, so a ticket phrased in a way the reranker dislikes still gets tried.
        List<IncidentSearchResult.Hit> eligible = new ArrayList<>();
        for (IncidentSearchResult.Hit h : hits) {
            if (eligible.isEmpty() || h.relevance() >= cfg.contextMinRelevance) {
                eligible.add(h);
            }
        }
        hits = eligible;
        Map<String, String> supersededBy = new LinkedHashMap<>();
        if (cfg.supersedeOutdated) {
            // Age only suggests a fix is outdated, so it takes a clearly relevant current source to replace it. A
            // recorded change says so outright, so any current source that made it this far is enough.
            String current = hits.stream()
                    .filter(h -> !outdated(h, cfg) && h.relevance() >= cfg.supersedeMinRelevance)
                    .map(IncidentSearchResult.Hit::number).findFirst().orElse(coveringArticle);
            String anyCurrent = current != null ? current : hits.stream().filter(h -> !outdated(h, cfg))
                    .map(IncidentSearchResult.Hit::number).findFirst().orElse(null);
            List<IncidentSearchResult.Hit> kept = new ArrayList<>();
            for (IncidentSearchResult.Hit h : hits) {
                String by = h.change() != null ? anyCurrent : outdated(h, cfg) ? current : null;
                if (by != null) {
                    supersededBy.put(h.number(), by);
                } else {
                    kept.add(h);
                }
            }
            hits = kept;
        }
        int before = 0;
        for (IncidentSearchResult.Hit h : hits.subList(0, Math.min(maxIncidents, hits.size()))) {
            before += fullBlock(h, cfg).length();
        }
        List<String> blocks = new ArrayList<>();
        List<String> numbers = new ArrayList<>();
        Map<String, List<String>> sameFix = new LinkedHashMap<>();
        int merged = 0;
        int dropped = 0;
        if (cfg.compressionEnabled) {
            ContextCompressor.Result r = ContextCompressor.compress(hits, ticketText, cfg, scorer, maxIncidents);
            for (ContextCompressor.Entry e : r.entries()) {
                IncidentSearchResult.Hit h = e.hit();
                blocks.add(header(h, cfg) + "\nProblem: " + h.shortDescription() + "\nResolution: " + e.resolution()
                        + (e.sameFixAs().isEmpty() ? "" : "\n(The same fix also resolved " + String.join(", ", e.sameFixAs()) + ".)")
                        + "\n\n");
                numbers.add(h.number());
                if (!e.sameFixAs().isEmpty()) {
                    sameFix.put(h.number(), e.sameFixAs());
                }
            }
            merged = r.duplicatesMerged();
            dropped = r.sentencesDropped();
        } else {
            for (IncidentSearchResult.Hit h : hits.subList(0, Math.min(maxIncidents, hits.size()))) {
                blocks.add(fullBlock(h, cfg));
                numbers.add(h.number());
            }
        }

        StringBuilder out = new StringBuilder();
        List<String> used = new ArrayList<>();
        boolean trimmed = false;
        for (int i = 0; i < blocks.size(); i++) {
            String block = blocks.get(i);
            if (out.length() + block.length() > cfg.maxContextChars) {
                // The best incident goes in even if it has to be cut, so a low budget can't empty the prompt.
                if (used.isEmpty()) {
                    out.append(block, 0, Math.max(0, cfg.maxContextChars));
                    used.add(numbers.get(i));
                }
                trimmed = true;
                break;
            }
            out.append(block);
            used.add(numbers.get(i));
        }
        sameFix.keySet().retainAll(used);
        return new Context(out.toString().trim(), used, sameFix, supersededBy, trimmed, before, merged, dropped);
    }

    private static String header(IncidentSearchResult.Hit h, AppSettings.Incidents cfg) {
        String label = h.change() != null
                ? ", OUTDATED: resolved before the change \"" + h.change().title() + "\" on " + DAY.format(h.change().effectiveAt())
                : cfg.outdatedAfterDays <= 0 ? "" : outdated(h, cfg) ? ", MAY BE OUTDATED" : ", current";
        return "[" + h.number() + "] " + h.category() + ", resolved " + DAY.format(h.resolvedAt())
                + " (" + age(h.ageDays()) + label + ")"
                + (h.assignmentGroup() == null ? "" : ", group " + h.assignmentGroup())
                + (h.product() == null ? "" : ", product " + h.product())
                + (h.location() == null ? "" : ", location " + h.location());
    }

    /** The uncompressed form: everything about the incident, description included. */
    private static String fullBlock(IncidentSearchResult.Hit h, AppSettings.Incidents cfg) {
        return header(h, cfg) + "\nProblem: " + h.shortDescription() + "\n"
                + (h.description() == null ? "" : "Details: " + clip(h.description(), 1500) + "\n")
                + "Resolution: " + h.resolution() + "\n\n";
    }

    static String age(double days) {
        if (days < 1) {
            return "today";
        }
        if (days < 60) {
            return Math.round(days) + " days ago";
        }
        if (days < 730) {
            return Math.round(days / 30.4) + " months ago";
        }
        return String.format(Locale.ROOT, "%.1f years ago", days / 365.25);
    }

    /**
     * One pass, so ticket text containing "{incidents}" can't alter the prompt. A template saved before knowledge
     * articles existed has no {articles}, so they go in front of the incidents instead of being lost.
     */
    static String fill(String template, String articles, String incidents, String ticket) {
        String incidentText = template.contains("{articles}") || "(none)".equals(articles)
                ? incidents : "Knowledge articles:\n" + articles + "\n\nPast incidents:\n" + incidents;
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String value = switch (m.group(1)) {
                case "articles" -> articles;
                case "incidents" -> incidentText;
                default -> ticket;
            };
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + " …";
    }
}
