package com.resolvedesk.incident;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.privacy.PiiRedactor;
import com.resolvedesk.rerank.CrossEncoderReranker;
import com.resolvedesk.search.SearchResult;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.document.LongField;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.queryparser.simple.SimpleQueryParser;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.FieldExistsQuery;
import org.apache.lucene.search.KnnFloatVectorQuery;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Finds knowledge articles and past resolved incidents for a new ticket. The stages follow the advanced RAG
 * pipeline, with both sources searched side by side:
 * <ol>
 *   <li>Query rewriting and expansion: one LLM call writes alternative queries and related terms.</li>
 *   <li>Metadata filtering: resolved incidents, or published, active, unexpired articles, in the same category,
 *       and in FILTER mode with the same product, location or group.</li>
 *   <li>Multi-query hybrid retrieval: for each source, every query runs as BM25 (with the expansion terms at a low
 *       weight) and as HNSW vector search.</li>
 *   <li>Fusion: reciprocal rank fusion merges each source's ranked lists.</li>
 *   <li>Reranking: one cross-encoder pass scores the ticket against every candidate from both sources.</li>
 *   <li>Metadata boost and recency: relevance is scaled by how well product, location and group match, and by
 *       how recently the incident was resolved or the article was updated (see {@link Recency}).</li>
 *   <li>Change awareness: an incident resolved before a change event that applies to it (see {@link ChangeEvent})
 *       keeps only a small share of its score. Articles updated before one are flagged, not demoted.</li>
 * </ol>
 * Everything returned has personal data masked by {@link PiiRedactor}: these records are shown to other people and
 * sent to the model. Ranking uses the original text, which never leaves this class.
 * Context compression and generation follow in {@link ResolutionService}.
 */
@Service
public class IncidentSearchService {
    private static final Logger log = LoggerFactory.getLogger(IncidentSearchService.class);

    private final SettingsService settings;
    private final IncidentIndex index;
    private final KnowledgeIndex knowledge;
    private final OllamaClient ollama;
    private final CrossEncoderReranker reranker;
    private final QueryRewriter rewriter;
    private final ChangeService changes;
    private final PiiRedactor redactor;
    private Supplier<Instant> clock = Instant::now;

    public IncidentSearchService(SettingsService settings, IncidentIndex index, KnowledgeIndex knowledge,
                                 OllamaClient ollama, CrossEncoderReranker reranker, QueryRewriter rewriter,
                                 ChangeService changes, PiiRedactor redactor) {
        this.settings = settings;
        this.index = index;
        this.knowledge = knowledge;
        this.ollama = ollama;
        this.reranker = reranker;
        this.rewriter = rewriter;
        this.changes = changes;
        this.redactor = redactor;
    }

    /** Masks personal data in text with the current privacy settings, for callers that publish what they write. */
    public String mask(String text) {
        return redactor.redact(text, settings.get().privacy);
    }

    /**
     * Masks personal data that isn't already in {@code own}, such as the requester's own ticket, so an answer can
     * repeat their details back to them but nobody else's.
     */
    public String maskExcept(String text, String own, java.util.Collection<String> alsoAllowed) {
        AppSettings.Privacy p = settings.get().privacy;
        Set<String> allowed = new HashSet<>(redactor.values(own, p));
        allowed.addAll(alsoAllowed);
        return redactor.redact(text, p, allowed).text();
    }

    /** For tests that need a fixed "today". */
    void setClock(Supplier<Instant> clock) {
        this.clock = clock;
    }

    Supplier<Instant> clock() {
        return clock;
    }

    private static final class Candidate {
        final int doc;
        double fused;
        Integer keywordRank;
        Integer vectorRank;
        Float vectorScore;
        int matchedQueries;
        boolean expansionMatch;
        Ticket ticket;
        Article article;
        Float rerankScore;
        double relevance;
        int relevanceRank;
        Double metadataMatch;
        double ageDays;
        double recency = 1;
        double score;
        ChangeEvent change;

        Candidate(int doc) {
            this.doc = doc;
        }

        /** What the cross-encoder reads: the problem together with its fix. */
        String passage() {
            if (ticket != null) {
                return ticket.problemText() + "\nResolution: " + ticket.resolution();
            }
            String steps = article.steps().length() > 1500 ? article.steps().substring(0, 1500) : article.steps();
            return article.problemText() + "\nSteps: " + steps;
        }

        Instant date() {
            return ticket != null ? ticket.resolvedAt() : article.updatedAt();
        }
    }

    /** The metadata a ticket brought, already normalized. Empty values are left out. */
    record Metadata(Map<String, String> byField) {
        static final String PRODUCT = "product";
        static final String LOCATION = "location";
        static final String GROUP = "group";

        static Metadata of(IncidentQuery q) {
            Map<String, String> m = new LinkedHashMap<>();
            put(m, PRODUCT, q.product());
            put(m, LOCATION, q.location());
            put(m, GROUP, q.assignmentGroup());
            return new Metadata(m);
        }

        private static void put(Map<String, String> m, String field, String value) {
            if (value != null && !value.isBlank()) {
                m.put(field, LuceneStore.key(value));
            }
        }

        boolean isEmpty() {
            return byField.isEmpty();
        }

        /**
         * 1 per matching field, 0.5 when the record doesn't say, 0 for a different value, averaged. Articles have no
         * assignment group, so for them that field is skipped. Null when nothing applies.
         */
        Double match(String product, String location, String group, boolean hasGroup) {
            double sum = 0;
            int n = 0;
            for (Map.Entry<String, String> e : byField.entrySet()) {
                String theirs;
                switch (e.getKey()) {
                    case PRODUCT -> theirs = product;
                    case LOCATION -> theirs = location;
                    default -> {
                        if (!hasGroup) {
                            continue;
                        }
                        theirs = group;
                    }
                }
                String k = LuceneStore.key(theirs);
                sum += k == null ? 0.5 : k.equals(e.getValue()) ? 1 : 0;
                n++;
            }
            return n == 0 ? null : sum / n;
        }
    }

    /** As someone with no special access: public tickets only. */
    public IncidentSearchResult search(IncidentQuery q) {
        return search(q, Viewer.PUBLIC);
    }

    /**
     * @param viewer who the results are for. Restricted tickets they can't see are filtered out in the Lucene query
     *               itself, so they are never retrieved, reranked, or sent to a model.
     */
    public IncidentSearchResult search(IncidentQuery q, Viewer viewer) {
        AppSettings cfg = settings.get();
        AppSettings.Incidents ic = cfg.incidents;
        boolean rerank = q.rerank() != null ? q.rerank() : ic.rerankEnabled;
        boolean recency = q.recency() != null ? q.recency() : ic.recencyEnabled;
        var scoring = new IncidentSearchResult.Scoring(rerank, recency, ic.recencyHalfLifeDays, ic.recencyWeight,
                ic.maxAgeDays, ic.metadataMode.name(), ic.metadataWeight, ic.changeAwareEnabled, ic.changeWeight);
        // Each store is read under its own lock. Either may be empty, and the search runs on whatever exists.
        IncidentSearchResult r = index.withSearcher(null, incidents -> withKnowledge(q, viewer, cfg, rerank, recency, scoring, incidents));
        return r != null ? r : withKnowledge(q, viewer, cfg, rerank, recency, scoring, null);
    }

    private IncidentSearchResult withKnowledge(IncidentQuery q, Viewer viewer, AppSettings cfg, boolean rerank, boolean recency,
                                               IncidentSearchResult.Scoring scoring, IndexSearcher incidents) {
        IncidentSearchResult r = cfg.knowledge.enabled
                ? knowledge.withSearcher(null, articles -> run(q, viewer, cfg, rerank, recency, scoring, incidents, articles))
                : null;
        if (r != null) {
            return r;
        }
        try {
            return run(q, viewer, cfg, rerank, recency, scoring, incidents, null);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private IncidentSearchResult run(IncidentQuery q, Viewer viewer, AppSettings cfg, boolean rerank, boolean recency,
                                     IncidentSearchResult.Scoring scoring, IndexSearcher incidentSearcher,
                                     IndexSearcher articleSearcher) throws IOException {
        long started = System.currentTimeMillis();
        AppSettings.Incidents ic = cfg.incidents;
        AppSettings.Knowledge kc = cfg.knowledge;
        var noCoverage = new IncidentSearchResult.Coverage(false, false, null, null, kc.coveredMinRelevance);
        if (incidentSearcher == null && articleSearcher == null) {
            return new IncidentSearchResult(List.of(), List.of(), noCoverage, List.of(), List.of(), List.of(),
                    List.of("No tickets or knowledge articles have been added yet."), scoring, 0);
        }
        Instant now = clock.get();
        int topK = q.topK() != null ? Math.max(1, Math.min(q.topK(), 100)) : ic.topK;
        Ticket.Category category = q.category() == null || q.category().isBlank() ? null : Ticket.Category.parse(q.category());
        String shortDescription = q.shortDescription().trim();
        String ticketText = q.description() == null || q.description().isBlank()
                ? shortDescription : shortDescription + "\n" + q.description().trim();
        Metadata metadata = ic.metadataMode == AppSettings.MetadataMode.OFF ? new Metadata(Map.of()) : Metadata.of(q);
        List<SearchResult.Stage> trace = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        // 1. Query rewriting and expansion. The original ticket text always runs, so a failed call only costs recall.
        List<String> queries = new ArrayList<>();
        queries.add(ticketText);
        List<String> expansions = new ArrayList<>();
        boolean rewrite = q.rewrite() != null ? q.rewrite() : ic.rewriteEnabled;
        boolean expand = q.expand() != null ? q.expand() : ic.expansionEnabled;
        if (rewrite || expand) {
            long t = System.currentTimeMillis();
            try {
                QueryRewriter.Rewrite r = rewriter.rewrite(category, shortDescription, q.description(),
                        rewrite ? ic.rewriteCount : 0, expand ? ic.maxExpansionTerms : 0, cfg);
                queries.addAll(r.queries());
                expansions.addAll(r.expansions());
                long millis = System.currentTimeMillis() - t;
                if (rewrite) {
                    trace.add(new SearchResult.Stage("Query rewrite", r.queries().size(), millis, null));
                }
                if (expand) {
                    trace.add(new SearchResult.Stage("Query expansion", r.expansions().size(), rewrite ? 0 : millis,
                            String.join(", ", r.expansions())));
                }
                if (r.queries().isEmpty() && r.expansions().isEmpty()) {
                    warnings.add("Query rewriting returned nothing usable, so only the ticket text was searched.");
                }
            } catch (RuntimeException e) {
                log.warn("Query rewriting failed", e);
                warnings.add("Query rewriting and expansion were skipped: " + e.getMessage());
            }
        }

        // Extra queries, such as the gaps the AI specialist's critic asked to research, join the multi-query search.
        if (q.extraQueries() != null && !q.extraQueries().isEmpty()) {
            List<String> extra = new ArrayList<>();
            for (String e : q.extraQueries()) {
                String v = e == null ? "" : e.trim();
                if (!v.isEmpty() && queries.stream().noneMatch(v::equalsIgnoreCase) && extra.size() < 12) {
                    extra.add(v);
                }
            }
            queries.addAll(extra);
            trace.add(new SearchResult.Stage("Research queries", extra.size(), 0, String.join(" | ", extra)));
        }

        // 2-4. Metadata filtering, multi-query hybrid retrieval and fusion, for each source.
        Map<String, List<float[]>> vectorCache = new HashMap<>();
        List<Candidate> incidents = List.of();
        List<Candidate> articles = List.of();
        Retrieval incidentStats = null;
        Retrieval articleStats = null;
        if (incidentSearcher != null) {
            Map<String, Float> fields = fields(
                    IncidentIndex.SHORT, ic.shortDescriptionBoost,
                    IncidentIndex.DESCRIPTION, ic.descriptionBoost,
                    IncidentIndex.RESOLUTION, ic.resolutionBoost);
            Query filter = incidentFilter(category, ic, metadata, q.excludeNumber(), now,
                    cfg.access.enabled ? viewer : Viewer.SYSTEM);
            if (cfg.access.enabled && !viewer.unrestricted()) {
                // No count: it would tell the viewer how many hidden cases look like their ticket.
                trace.add(new SearchResult.Stage("Access filter", 0, 0, "searching as " + viewer.label()
                        + ": restricted cases only within the viewer's own groups"));
            }
            if (ic.metadataMode == AppSettings.MetadataMode.FILTER && !metadata.isEmpty()) {
                trace.add(new SearchResult.Stage("Metadata filter", incidentSearcher.count(filter), 0,
                        String.join(", ", metadata.byField().values())));
            }
            incidentStats = retrieve(incidentSearcher, index, fields, filter, queries, expansions,
                    ic.expansionBoost, ic.keywordTopK, ic.vectorTopK, ic.rrfK, vectorCache, warnings);
            incidents = incidentStats.candidates();
        }
        if (articleSearcher != null) {
            Map<String, Float> fields = fields(
                    KnowledgeIndex.TITLE, kc.titleBoost,
                    KnowledgeIndex.SYMPTOMS, kc.symptomsBoost,
                    KnowledgeIndex.KEYWORDS, kc.keywordsBoost,
                    KnowledgeIndex.STEPS, kc.stepsBoost);
            Query filter = articleFilter(category, ic, metadata, now);
            articleStats = retrieve(articleSearcher, knowledge, fields, filter, queries, expansions,
                    ic.expansionBoost, kc.keywordTopK, kc.vectorTopK, ic.rrfK, vectorCache, warnings);
            articles = articleStats.candidates();
        }
        trace.add(new SearchResult.Stage("Keyword (BM25)", count(incidentStats, true) + count(articleStats, true),
                millis(incidentStats, true) + millis(articleStats, true),
                queries.size() + " queries" + (expansions.isEmpty() ? "" : ", " + expansions.size() + " expansion terms")
                        + split(incidentStats, articleStats, true)));
        trace.add(new SearchResult.Stage("Vector (HNSW)", count(incidentStats, false) + count(articleStats, false),
                millis(incidentStats, false) + millis(articleStats, false),
                queries.size() + " queries" + split(incidentStats, articleStats, false)));
        trace.add(new SearchResult.Stage("Fusion (RRF)", incidents.size() + articles.size(), 0,
                "k " + ic.rrfK + (articleSearcher == null ? "" : " · " + incidents.size() + " incidents, " + articles.size() + " articles")));

        int pool = Math.max(topK, rerank ? ic.rerankCandidates : topK);
        incidents = new ArrayList<>(incidents.subList(0, Math.min(pool, incidents.size())));
        articles = new ArrayList<>(articles.subList(0, Math.min(rerank ? kc.rerankCandidates : kc.topK, articles.size())));
        if (incidentSearcher != null) {
            StoredFields stored = incidentSearcher.getIndexReader().storedFields();
            for (Candidate c : incidents) {
                c.ticket = IncidentIndex.toTicket(stored.document(c.doc));
            }
        }
        if (articleSearcher != null) {
            StoredFields stored = articleSearcher.getIndexReader().storedFields();
            for (Candidate c : articles) {
                c.article = KnowledgeIndex.toArticle(stored.document(c.doc));
            }
        }

        // 5. Relevance: cross-encoder score, or each source's fused score scaled to 0..1 when the reranker can't run.
        normalize(incidents);
        normalize(articles);
        List<Candidate> all = new ArrayList<>(incidents);
        all.addAll(articles);
        if (rerank && !all.isEmpty()) {
            rerank(ticketText, all, cfg, trace, warnings);
            if (all.get(0).rerankScore == null) {
                normalize(incidents);
                normalize(articles);
            }
        }

        // 6. Metadata boost and recency. Both multiply relevance, so neither can promote an unrelated record.
        long t = System.currentTimeMillis();
        boolean boost = ic.metadataMode == AppSettings.MetadataMode.BOOST && !metadata.isEmpty();
        List<ChangeEvent> changeEvents = ic.changeAwareEnabled ? changes.all() : List.of();
        int movedIncidents = score(incidents, metadata, boost, recency, ic.minRelevance, ic.metadataWeight,
                ic.recencyHalfLifeDays, ic.recencyWeight, now, topK, changeEvents, ic.changeWeight);
        int movedArticles = score(articles, metadata, boost, recency, ic.minRelevance, ic.metadataWeight,
                kc.recencyHalfLifeDays, kc.recencyWeight, now, kc.topK, changeEvents, 0);
        if (boost || recency) {
            List<String> parts = new ArrayList<>();
            if (boost) {
                parts.add("metadata weight " + fmt(ic.metadataWeight));
            }
            if (recency) {
                parts.add("half-life " + fmt(ic.recencyHalfLifeDays) + " days, weight " + fmt(ic.recencyWeight));
            }
            parts.add((movedIncidents + movedArticles) + " moved");
            trace.add(new SearchResult.Stage(boost && recency ? "Metadata + recency" : boost ? "Metadata boost" : "Recency",
                    incidents.size() + articles.size(), System.currentTimeMillis() - t, String.join(", ", parts)));
        }
        if (!changeEvents.isEmpty()) {
            long before = incidents.stream().filter(c -> c.change != null).count();
            long stale = articles.stream().filter(c -> c.change != null).count();
            trace.add(new SearchResult.Stage("Change-aware", (int) before, 0, changeEvents.size() + " changes, "
                    + before + " incidents resolved before one (score × " + fmt(1 - ic.changeWeight) + ")"
                    + (stale == 0 ? "" : ", " + stale + " articles updated before one")));
        }

        long pt = System.currentTimeMillis();
        Masker mask = new Masker(cfg.privacy);
        List<IncidentSearchResult.Hit> hits = new ArrayList<>();
        for (int i = 0; i < Math.min(topK, incidents.size()); i++) {
            Candidate c = incidents.get(i);
            Ticket k = c.ticket;
            hits.add(new IncidentSearchResult.Hit(i + 1, c.relevanceRank, k.number(), k.category(), mask.apply(k.shortDescription()),
                    mask.apply(k.description()), mask.apply(k.resolution()), k.assignmentGroup(), k.product(), k.location(), k.openedAt(),
                    k.resolvedAt(), c.ageDays, c.keywordRank, c.vectorRank, c.vectorScore, c.matchedQueries,
                    c.expansionMatch, c.fused, c.rerankScore, c.relevance, c.metadataMatch, c.recency, c.score,
                    IncidentSearchResult.ChangeRef.of(c.change)));
        }
        List<IncidentSearchResult.ArticleHit> articleHits = new ArrayList<>();
        for (int i = 0; i < Math.min(kc.topK, articles.size()); i++) {
            Candidate c = articles.get(i);
            Article a = c.article;
            articleHits.add(new IncidentSearchResult.ArticleHit(i + 1, c.relevanceRank, a.number(), a.category(),
                    mask.apply(a.title()), mask.apply(a.symptoms()), mask.apply(a.cause()), mask.apply(a.steps()), a.keywords(), a.product(), a.location(),
                    a.updatedAt(), c.ageDays, c.keywordRank, c.vectorRank, c.matchedQueries, c.expansionMatch,
                    c.fused, c.rerankScore, c.relevance, c.metadataMatch, c.recency, c.score,
                    IncidentSearchResult.ChangeRef.of(c.change)));
        }
        if (cfg.privacy.enabled) {
            trace.add(new SearchResult.Stage("PII redaction", mask.total, System.currentTimeMillis() - pt,
                    mask.total == 0 ? "nothing to mask" : mask.summary()));
        }
        IncidentSearchResult.Coverage coverage = noCoverage;
        if (articleSearcher != null) {
            // Coverage is judged on relevance, not the final score: an old article that fits is still documentation.
            IncidentSearchResult.ArticleHit best = articleHits.stream()
                    .max(Comparator.comparingDouble(IncidentSearchResult.ArticleHit::relevance)).orElse(null);
            // Without reranker scores, relevance is relative (the top result is always 1), and vector search always
            // returns its nearest article. So the article must also share words with the ticket to count.
            boolean covered = best != null && best.relevance() >= kc.coveredMinRelevance
                    && (best.rerankScore() != null || best.keywordRank() != null);
            coverage = new IncidentSearchResult.Coverage(true, covered,
                    best == null ? null : best.number(), best == null ? null : best.relevance(), kc.coveredMinRelevance);
        }
        return new IncidentSearchResult(hits, articleHits, coverage, queries, expansions, trace, warnings, scoring,
                System.currentTimeMillis() - started);
    }

    /** Masks each returned text field and keeps a tally for the trace. */
    private final class Masker {
        final AppSettings.Privacy cfg;
        final Map<String, Integer> counts = new LinkedHashMap<>();
        int total;

        Masker(AppSettings.Privacy cfg) {
            this.cfg = cfg;
        }

        String apply(String text) {
            if (text == null || !cfg.enabled) {
                return text;
            }
            PiiRedactor.Result r = redactor.redact(text, cfg, Set.of());
            r.counts().forEach((k, v) -> counts.merge(k, v, Integer::sum));
            total += r.total();
            return r.text();
        }

        String summary() {
            List<String> parts = new ArrayList<>();
            counts.forEach((k, v) -> parts.add(v + " " + k.toLowerCase(java.util.Locale.ROOT)));
            return String.join(", ", parts) + " masked";
        }
    }

    private record Retrieval(List<Candidate> candidates, int keywordHits, int vectorHits, long keywordMillis,
                             long vectorMillis) {}

    private Retrieval retrieve(IndexSearcher searcher, LuceneStore store, Map<String, Float> fields,
                               Query filter, List<String> queries, List<String> expansions, float expansionBoost,
                               int keywordTopK, int vectorTopK, int rrfK, Map<String, List<float[]>> vectorCache,
                               List<String> warnings) throws IOException {
        long t = System.currentTimeMillis();
        SimpleQueryParser parser = parser(store.analyzer(), fields, 0);
        Query expansionQuery = expansionQuery(expansions, expansionBoost, store.analyzer(), fields);
        List<ScoreDoc[]> keywordLists = new ArrayList<>();
        for (String text : queries) {
            BooleanQuery.Builder kq = new BooleanQuery.Builder().add(parser.parse(text), BooleanClause.Occur.SHOULD);
            if (expansionQuery != null) {
                kq.add(new BoostQuery(expansionQuery, expansionBoost), BooleanClause.Occur.SHOULD);
            }
            keywordLists.add(searcher.search(withFilter(kq.build(), filter), keywordTopK).scoreDocs);
        }
        Set<Integer> expansionDocs = new HashSet<>();
        if (expansionQuery != null) {
            for (ScoreDoc d : searcher.search(withFilter(expansionQuery, filter), keywordTopK).scoreDocs) {
                expansionDocs.add(d.doc);
            }
        }
        long keywordMillis = System.currentTimeMillis() - t;

        t = System.currentTimeMillis();
        List<ScoreDoc[]> vectorLists = new ArrayList<>();
        try {
            for (float[] v : embedQueries(store, queries, vectorCache)) {
                vectorLists.add(searcher.search(new KnnFloatVectorQuery(LuceneStore.VECTOR, v, vectorTopK, filter), vectorTopK).scoreDocs);
            }
        } catch (OllamaClient.UnavailableException | OllamaClient.RequestException e) {
            String w = "Vector search was skipped, so these are keyword matches only: " + e.getMessage();
            if (!warnings.contains(w)) {
                warnings.add(w);
            }
        }
        long vectorMillis = System.currentTimeMillis() - t;

        List<Candidate> fused = fuse(keywordLists, vectorLists, rrfK);
        fused.forEach(c -> c.expansionMatch = expansionDocs.contains(c.doc));
        return new Retrieval(fused, keywordLists.stream().mapToInt(a -> a.length).sum(),
                vectorLists.stream().mapToInt(a -> a.length).sum(), keywordMillis, vectorMillis);
    }

    /** Embeds the queries once per embedding setup. Both stores normally share one, so this is one call. */
    private List<float[]> embedQueries(LuceneStore store, List<String> queries, Map<String, List<float[]>> cache) {
        AppSettings.IndexSpec spec = store.spec();
        String key = spec.embeddingModel + "|" + spec.queryPrefix + "|" + spec.embedNumCtx;
        List<float[]> vectors = cache.computeIfAbsent(key, k -> ollama.embed(spec.embeddingModel,
                queries.stream().map(x -> spec.queryPrefix + x).toList(), spec.embedNumCtx));
        for (float[] v : vectors) {
            if (v.length != store.dimensions()) {
                throw new OllamaClient.RequestException(500, "The query embedding has " + v.length
                        + " dimensions but the index has " + store.dimensions() + ".");
            }
        }
        return vectors;
    }

    /**
     * @param changes      change events to check, empty when change awareness is off
     * @param changeWeight how much of the score a change takes away; 0 flags without demoting, as for articles
     */
    private static int score(List<Candidate> candidates, Metadata metadata, boolean boost, boolean recency,
                             double minRelevance, double metadataWeight, double halfLife, double recencyWeight,
                             Instant now, int topK, List<ChangeEvent> changes, double changeWeight) {
        candidates.removeIf(c -> c.relevance < minRelevance);
        candidates.sort(Comparator.comparingDouble((Candidate c) -> c.relevance).reversed());
        for (int i = 0; i < candidates.size(); i++) {
            candidates.get(i).relevanceRank = i + 1;
        }
        for (Candidate c : candidates) {
            c.score = c.relevance;
            if (!metadata.isEmpty()) {
                c.metadataMatch = c.ticket != null
                        ? metadata.match(c.ticket.product(), c.ticket.location(), c.ticket.assignmentGroup(), true)
                        : metadata.match(c.article.product(), c.article.location(), null, false);
            }
            if (boost && c.metadataMatch != null) {
                c.score *= (1 - metadataWeight) + metadataWeight * c.metadataMatch;
            }
            c.ageDays = Recency.ageDays(c.date(), now);
            c.recency = Recency.decay(c.ageDays, halfLife);
            if (recency) {
                c.score = Recency.combine(c.score, c.recency, recencyWeight);
            }
            if (!changes.isEmpty()) {
                c.change = c.ticket != null
                        ? ChangeEvent.first(changes, ch -> ch.outdates(c.ticket))
                        : ChangeEvent.first(changes, ch -> ch.outdates(c.article));
                if (c.change != null) {
                    c.score *= 1 - changeWeight;
                }
            }
        }
        boolean demoted = changeWeight > 0 && candidates.stream().anyMatch(c -> c.change != null);
        if (!boost && !recency && !demoted) {
            return 0;
        }
        candidates.sort(Comparator.comparingDouble((Candidate c) -> c.score).reversed()
                .thenComparing(Candidate::date, Comparator.reverseOrder()));
        int moved = 0;
        for (int i = 0; i < Math.min(topK, candidates.size()); i++) {
            moved += candidates.get(i).relevanceRank != i + 1 ? 1 : 0;
        }
        return moved;
    }

    private static void normalize(List<Candidate> candidates) {
        double max = candidates.isEmpty() ? 1 : candidates.stream().mapToDouble(c -> c.fused).max().orElse(1);
        candidates.forEach(c -> c.relevance = c.fused / max);
    }

    private static Query incidentFilter(Ticket.Category category, AppSettings.Incidents ic, Metadata metadata,
                                        String excludeNumber, Instant now, Viewer viewer) {
        BooleanQuery.Builder b = new BooleanQuery.Builder()
                .add(new TermQuery(new Term(IncidentIndex.SEARCHABLE, "1")), BooleanClause.Occur.FILTER);
        if (category != null && ic.sameCategoryOnly) {
            b.add(new TermQuery(new Term(IncidentIndex.CATEGORY, category.name())), BooleanClause.Occur.FILTER);
        }
        if (ic.maxAgeDays > 0) {
            long cutoff = now.minusSeconds(86_400L * ic.maxAgeDays).toEpochMilli();
            b.add(LongField.newRangeQuery(IncidentIndex.RESOLVED, cutoff, Long.MAX_VALUE), BooleanClause.Occur.FILTER);
        }
        if (ic.metadataMode == AppSettings.MetadataMode.FILTER) {
            Map<String, String> keyFields = Map.of(Metadata.PRODUCT, IncidentIndex.PRODUCT_KEY,
                    Metadata.LOCATION, IncidentIndex.LOCATION_KEY, Metadata.GROUP, IncidentIndex.GROUP_KEY);
            metadata.byField().forEach((field, value) ->
                    b.add(new TermQuery(new Term(keyFields.get(field), value)), BooleanClause.Occur.FILTER));
        }
        if (excludeNumber != null && !excludeNumber.isBlank()) {
            b.add(new TermQuery(new Term(IncidentIndex.NUMBER, excludeNumber)), BooleanClause.Occur.MUST_NOT);
        }
        if (!viewer.unrestricted()) {
            b.add(viewer.filter(), BooleanClause.Occur.FILTER);
        }
        return b.build();
    }

    /** Only articles employees may rely on: published, active, unexpired. The age limit doesn't apply to them. */
    private static Query articleFilter(Ticket.Category category, AppSettings.Incidents ic, Metadata metadata, Instant now) {
        BooleanQuery.Builder b = new BooleanQuery.Builder().add(KnowledgeIndex.usable(now), BooleanClause.Occur.FILTER);
        if (category != null && ic.sameCategoryOnly) {
            b.add(new TermQuery(new Term(KnowledgeIndex.CATEGORY, category.name())), BooleanClause.Occur.FILTER);
        }
        if (ic.metadataMode == AppSettings.MetadataMode.FILTER) {
            Map<String, String> keyFields = Map.of(Metadata.PRODUCT, KnowledgeIndex.PRODUCT_KEY,
                    Metadata.LOCATION, KnowledgeIndex.LOCATION_KEY);
            // An article applies to every location unless it names one, so only a named, different one is excluded.
            metadata.byField().forEach((field, value) -> {
                if (keyFields.containsKey(field)) {
                    b.add(new BooleanQuery.Builder()
                            .add(new TermQuery(new Term(keyFields.get(field), value)), BooleanClause.Occur.SHOULD)
                            .add(new BooleanQuery.Builder()
                                    .add(new MatchAllDocsQuery(), BooleanClause.Occur.FILTER)
                                    .add(new FieldExistsQuery(keyFields.get(field)), BooleanClause.Occur.MUST_NOT)
                                    .build(), BooleanClause.Occur.SHOULD)
                            .build(), BooleanClause.Occur.FILTER);
                }
            });
        }
        return b.build();
    }

    private static Query withFilter(Query query, Query filter) {
        return new BooleanQuery.Builder().add(query, BooleanClause.Occur.MUST).add(filter, BooleanClause.Occur.FILTER).build();
    }

    /** Pairs of field name and boost. Fields with a zero boost are left out. */
    private static Map<String, Float> fields(Object... pairs) {
        Map<String, Float> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            float boost = (Float) pairs[i + 1];
            if (boost > 0) {
                out.put((String) pairs[i], boost);
            }
        }
        if (out.isEmpty()) {
            out.put((String) pairs[0], 1f);
        }
        return out;
    }

    private static SimpleQueryParser parser(Analyzer analyzer, Map<String, Float> fields, int flags) {
        // Flags 0 turns operators off: ticket text like "Wi-Fi drops" or "error -5" is plain words, not syntax.
        SimpleQueryParser parser = new SimpleQueryParser(analyzer, fields, flags);
        parser.setDefaultOperator(BooleanClause.Occur.SHOULD);
        return parser;
    }

    /** Each expansion term as a phrase, so "pay stub" matches those words together, not every "pay". */
    private static Query expansionQuery(List<String> expansions, float boost, Analyzer analyzer, Map<String, Float> fields) {
        if (expansions.isEmpty() || boost <= 0) {
            return null;
        }
        SimpleQueryParser phrases = parser(analyzer, fields, SimpleQueryParser.PHRASE_OPERATOR);
        BooleanQuery.Builder b = new BooleanQuery.Builder();
        int clauses = 0;
        for (String term : expansions) {
            Query q = phrases.parse("\"" + term.replace("\"", " ") + "\"");
            if (q != null) {
                b.add(q, BooleanClause.Occur.SHOULD);
                clauses++;
            }
        }
        return clauses == 0 ? null : b.build();
    }

    /** RRF: each list adds 1 / (k + rank). Sorted best first. */
    private static List<Candidate> fuse(List<ScoreDoc[]> keywordLists, List<ScoreDoc[]> vectorLists, int k) {
        Map<Integer, Candidate> merged = new LinkedHashMap<>();
        Map<Integer, Integer> queriesHit = new LinkedHashMap<>();
        for (int list = 0; list < Math.max(keywordLists.size(), vectorLists.size()); list++) {
            Set<Integer> seenThisQuery = new HashSet<>();
            if (list < keywordLists.size()) {
                ScoreDoc[] docs = keywordLists.get(list);
                for (int i = 0; i < docs.length; i++) {
                    Candidate c = merged.computeIfAbsent(docs[i].doc, Candidate::new);
                    c.fused += 1.0 / (k + i + 1);
                    c.keywordRank = c.keywordRank == null ? i + 1 : Math.min(c.keywordRank, i + 1);
                    seenThisQuery.add(docs[i].doc);
                }
            }
            if (list < vectorLists.size()) {
                ScoreDoc[] docs = vectorLists.get(list);
                for (int i = 0; i < docs.length; i++) {
                    Candidate c = merged.computeIfAbsent(docs[i].doc, Candidate::new);
                    c.fused += 1.0 / (k + i + 1);
                    if (c.vectorRank == null || i + 1 < c.vectorRank) {
                        c.vectorRank = i + 1;
                        c.vectorScore = docs[i].score;
                    }
                    seenThisQuery.add(docs[i].doc);
                }
            }
            seenThisQuery.forEach(d -> queriesHit.merge(d, 1, Integer::sum));
        }
        List<Candidate> out = new ArrayList<>(merged.values());
        out.forEach(c -> c.matchedQueries = queriesHit.getOrDefault(c.doc, 0));
        out.sort(Comparator.comparingDouble((Candidate c) -> c.fused).reversed().thenComparingInt(c -> c.doc));
        return out;
    }

    private void rerank(String ticketText, List<Candidate> candidates, AppSettings cfg,
                        List<SearchResult.Stage> trace, List<String> warnings) {
        if (!reranker.available(cfg.rerank)) {
            warnings.add("Reranking was skipped because the model isn't downloaded, so relevance is the fused score. "
                    + "You can get it in Settings > Reranking.");
            return;
        }
        long t = System.currentTimeMillis();
        try {
            // MS MARCO-style cross-encoders judge whether a passage answers the query, so the fix goes in with the
            // problem. Problem text alone scores paraphrases ("pay stubs" vs "payslip") near zero.
            float[] scores = reranker.score(ticketText, candidates.stream().map(Candidate::passage).toList(), cfg.rerank);
            for (int i = 0; i < scores.length; i++) {
                candidates.get(i).rerankScore = scores[i];
                candidates.get(i).relevance = scores[i];
            }
            trace.add(new SearchResult.Stage("Rerank (cross-encoder)", scores.length, System.currentTimeMillis() - t, null));
        } catch (Exception e) {
            log.warn("Incident reranking failed", e);
            warnings.add("Reranking failed, so relevance is the fused score: " + e.getMessage());
            candidates.forEach(c -> c.rerankScore = null);
        }
    }

    private static int count(Retrieval r, boolean keyword) {
        return r == null ? 0 : keyword ? r.keywordHits() : r.vectorHits();
    }

    private static long millis(Retrieval r, boolean keyword) {
        return r == null ? 0 : keyword ? r.keywordMillis() : r.vectorMillis();
    }

    private static String split(Retrieval incidents, Retrieval articles, boolean keyword) {
        if (articles == null) {
            return "";
        }
        return " · " + count(incidents, keyword) + " incident hits, " + count(articles, keyword) + " article hits";
    }

    private static String fmt(double d) {
        return d == Math.rint(d) ? Long.toString((long) d) : Double.toString(d);
    }
}
