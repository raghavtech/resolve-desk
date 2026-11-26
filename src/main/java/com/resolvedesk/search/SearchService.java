package com.resolvedesk.search;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.index.ChunkRecord;
import com.resolvedesk.index.F;
import com.resolvedesk.index.LuceneIndex;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.rerank.CrossEncoderReranker;
import org.apache.lucene.index.FloatVectorValues;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.ReaderUtil;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.KnnFloatVectorQuery;
import org.apache.lucene.search.PrefixQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermInSetQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TotalHits;
import org.apache.lucene.search.similarities.BM25Similarity;
import org.apache.lucene.search.uhighlight.DefaultPassageFormatter;
import org.apache.lucene.search.uhighlight.LengthGoalBreakIterator;
import org.apache.lucene.search.uhighlight.UnifiedHighlighter;
import org.apache.lucene.util.BytesRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

import java.io.IOException;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class SearchService {
    private static final Logger log = LoggerFactory.getLogger(SearchService.class);

    private final SettingsService settings;
    private final LuceneIndex index;
    private final OllamaClient ollama;
    private final CrossEncoderReranker reranker;

    public SearchService(SettingsService settings, LuceneIndex index, OllamaClient ollama, CrossEncoderReranker reranker) {
        this.settings = settings;
        this.index = index;
        this.ollama = ollama;
        this.reranker = reranker;
    }

    private static final class Candidate {
        final Fusion.Fused fused;
        final ChunkRecord chunk;
        Float rerankScore;

        Candidate(Fusion.Fused fused, ChunkRecord chunk) {
            this.fused = fused;
            this.chunk = chunk;
        }

        double score() {
            return rerankScore != null ? rerankScore : fused.score;
        }
    }

    public SearchResult search(SearchRequest req) {
        AppSettings cfg = settings.get();
        return index.withSearcher(new SearchResult(List.of(), List.of(), List.of("Nothing has been indexed yet."), 0),
                searcher -> run(req, cfg, searcher));
    }

    private SearchResult run(SearchRequest req, AppSettings cfg, IndexSearcher searcher) throws IOException {
        long started = System.currentTimeMillis();
        AppSettings.Retrieval r = cfg.retrieval;
        AppSettings.RetrievalMode mode = req.mode() != null ? req.mode() : r.mode;
        int topK = req.topK() != null ? Math.max(1, Math.min(req.topK(), 200)) : r.topK;
        List<SearchResult.Stage> trace = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        searcher.setSimilarity(new BM25Similarity(cfg.fullText.bm25K1, cfg.fullText.bm25B));
        Query filter = filter(req);
        // Parsed even in vector mode, since highlighting needs it. Invalid syntax only fails a search that uses it.
        Query keywordQuery = null;
        try {
            keywordQuery = KeywordQueries.build(req.query(), index.analyzer(), cfg.fullText);
        } catch (KeywordQueries.InvalidQueryException e) {
            if (mode != AppSettings.RetrievalMode.VECTOR) {
                throw new IllegalArgumentException(e.getMessage());
            }
        }

        ScoreDoc[] keywordDocs = new ScoreDoc[0];
        if (mode != AppSettings.RetrievalMode.VECTOR) {
            long t = System.currentTimeMillis();
            keywordDocs = searcher.search(withFilter(keywordQuery, filter), r.keywordTopK).scoreDocs;
            trace.add(new SearchResult.Stage("Keyword (BM25)", keywordDocs.length, System.currentTimeMillis() - t, null));
        }

        ScoreDoc[] vectorDocs = new ScoreDoc[0];
        if (mode != AppSettings.RetrievalMode.KEYWORD) {
            long t = System.currentTimeMillis();
            try {
                vectorDocs = vectorSearch(req.query(), filter, r, searcher);
                trace.add(new SearchResult.Stage("Vector (HNSW)", vectorDocs.length, System.currentTimeMillis() - t, null));
            } catch (OllamaClient.UnavailableException | OllamaClient.RequestException e) {
                if (mode == AppSettings.RetrievalMode.VECTOR) {
                    throw e;
                }
                warnings.add("Vector search was skipped, so these are keyword results only: " + e.getMessage());
            }
        }

        long t = System.currentTimeMillis();
        List<Fusion.Fused> fused = Fusion.fuse(keywordDocs, vectorDocs, r);
        trace.add(new SearchResult.Stage("Fusion", fused.size(), System.currentTimeMillis() - t, r.fusion.name()));

        boolean rerankRequested = req.rerank() != null ? req.rerank() : cfg.rerank.enabled;
        int pool = Math.max(topK, rerankRequested ? cfg.rerank.candidates : topK);
        List<Candidate> candidates = load(fused, pool, r.dedupeChunks, searcher);

        if (rerankRequested) {
            candidates = rerank(req.query(), candidates, cfg.rerank, trace, warnings);
        }
        candidates = limitPerFile(candidates, r.maxPerFile);

        if (r.mmrEnabled && candidates.size() > topK) {
            t = System.currentTimeMillis();
            candidates = diversify(candidates, topK, r.mmrLambda, searcher);
            trace.add(new SearchResult.Stage("MMR diversity", candidates.size(), System.currentTimeMillis() - t, "lambda " + r.mmrLambda));
        } else if (candidates.size() > topK) {
            candidates = new ArrayList<>(candidates.subList(0, topK));
        }

        t = System.currentTimeMillis();
        List<SearchHit> hits = toHits(candidates, keywordQuery, cfg.fullText, searcher);
        trace.add(new SearchResult.Stage("Highlight", hits.size(), System.currentTimeMillis() - t, null));
        return new SearchResult(hits, trace, warnings, System.currentTimeMillis() - started);
    }

    private static Query filter(SearchRequest req) {
        BooleanQuery.Builder b = new BooleanQuery.Builder();
        boolean any = false;
        if (req.extensions() != null && !req.extensions().isEmpty()) {
            List<BytesRef> terms = req.extensions().stream().map(BytesRef::new).toList();
            b.add(new TermInSetQuery(F.EXT, terms), BooleanClause.Occur.FILTER);
            any = true;
        }
        if (req.pathPrefix() != null && !req.pathPrefix().isBlank()) {
            b.add(new PrefixQuery(new Term(F.PATH, SettingsService.normalizePath(req.pathPrefix()))), BooleanClause.Occur.FILTER);
            any = true;
        }
        return any ? b.build() : null;
    }

    private static Query withFilter(Query query, Query filter) {
        if (filter == null) {
            return query;
        }
        return new BooleanQuery.Builder()
                .add(query, BooleanClause.Occur.MUST)
                .add(filter, BooleanClause.Occur.FILTER)
                .build();
    }

    private ScoreDoc[] vectorSearch(String text, Query filter, AppSettings.Retrieval r, IndexSearcher searcher) throws IOException {
        // Always embed with the spec the index was built with. A pending model change must not mix vector spaces.
        AppSettings.IndexSpec spec = index.activeSpec();
        float[] vector = ollama.embed(spec.embeddingModel, List.of(spec.queryPrefix + text), spec.embedNumCtx).get(0);
        if (vector.length != index.dimensions()) {
            throw new OllamaClient.RequestException(500, "The query embedding has " + vector.length
                    + " dimensions but the index has " + index.dimensions() + ".");
        }
        // Lucene's k doubles as HNSW's search breadth, so ask for more and keep the best vectorTopK.
        int k = Math.max(r.vectorTopK, r.vectorNumCandidates);
        ScoreDoc[] docs = searcher.search(new KnnFloatVectorQuery(F.VECTOR, vector, k, filter), k).scoreDocs;
        return Arrays.stream(docs)
                .filter(d -> d.score >= r.minVectorScore)
                .limit(r.vectorTopK)
                .toArray(ScoreDoc[]::new);
    }

    private static List<Candidate> load(List<Fusion.Fused> fused, int limit, boolean dedupe, IndexSearcher searcher) throws IOException {
        StoredFields stored = searcher.getIndexReader().storedFields();
        Set<String> seen = new HashSet<>();
        List<Candidate> out = new ArrayList<>();
        for (Fusion.Fused f : fused) {
            if (out.size() >= limit) {
                break;
            }
            ChunkRecord chunk = LuceneIndex.toChunkRecord(f.doc, stored.document(f.doc));
            if (!dedupe || seen.add(chunk.hash())) {
                out.add(new Candidate(f, chunk));
            }
        }
        return out;
    }

    private List<Candidate> rerank(String query, List<Candidate> candidates, AppSettings.Rerank cfg,
                                   List<SearchResult.Stage> trace, List<String> warnings) {
        if (candidates.isEmpty()) {
            return candidates;
        }
        if (!reranker.available(cfg)) {
            warnings.add("Reranking was skipped because the model isn't downloaded. You can get it in Settings > Reranking.");
            return candidates;
        }
        long t = System.currentTimeMillis();
        try {
            float[] scores = reranker.score(query, candidates.stream().map(c -> c.chunk.text()).toList(), cfg);
            List<Candidate> kept = new ArrayList<>();
            for (int i = 0; i < scores.length; i++) {
                Candidate c = candidates.get(i);
                c.rerankScore = scores[i];
                if (scores[i] >= cfg.minScore) {
                    kept.add(c);
                }
            }
            kept.sort(Comparator.comparingDouble(Candidate::score).reversed());
            trace.add(new SearchResult.Stage("Rerank", kept.size(), System.currentTimeMillis() - t, candidates.size() + " scored"));
            return kept;
        } catch (Exception e) {
            log.warn("Reranking failed", e);
            warnings.add("Reranking failed, so results keep their fused order: " + e.getMessage());
            candidates.forEach(c -> c.rerankScore = null);
            return candidates;
        }
    }

    private static List<Candidate> limitPerFile(List<Candidate> candidates, int maxPerFile) {
        Map<String, Integer> counts = new HashMap<>();
        List<Candidate> out = new ArrayList<>();
        for (Candidate c : candidates) {
            if (counts.merge(c.chunk.fileId(), 1, Integer::sum) <= maxPerFile) {
                out.add(c);
            }
        }
        return out;
    }

    private static List<Candidate> diversify(List<Candidate> candidates, int k, double lambda, IndexSearcher searcher) throws IOException {
        double[] relevance = candidates.stream().mapToDouble(Candidate::score).toArray();
        List<float[]> vectors = loadVectors(candidates, searcher);
        List<Candidate> out = new ArrayList<>();
        for (int i : Mmr.select(relevance, vectors, lambda, k)) {
            out.add(candidates.get(i));
        }
        return out;
    }

    private static List<float[]> loadVectors(List<Candidate> candidates, IndexSearcher searcher) throws IOException {
        Map<Integer, float[]> byDoc = new HashMap<>();
        List<LeafReaderContext> leaves = searcher.getIndexReader().leaves();
        Map<Integer, List<Integer>> docsByLeaf = new HashMap<>();
        for (Candidate c : candidates) {
            docsByLeaf.computeIfAbsent(ReaderUtil.subIndex(c.fused.doc, leaves), x -> new ArrayList<>()).add(c.fused.doc);
        }
        for (Map.Entry<Integer, List<Integer>> e : docsByLeaf.entrySet()) {
            LeafReaderContext leaf = leaves.get(e.getKey());
            FloatVectorValues values = leaf.reader().getFloatVectorValues(F.VECTOR);
            if (values == null) {
                continue;
            }
            // The iterator only moves forward, so visit each leaf's documents in order.
            e.getValue().sort(Integer::compare);
            for (int doc : e.getValue()) {
                int local = doc - leaf.docBase;
                if (values.docID() < local) {
                    values.advance(local);
                }
                if (values.docID() == local) {
                    byDoc.put(doc, values.vectorValue().clone());
                }
            }
        }
        List<float[]> out = new ArrayList<>();
        for (Candidate c : candidates) {
            out.add(byDoc.get(c.fused.doc));
        }
        return out;
    }

    private List<SearchHit> toHits(List<Candidate> candidates, Query keywordQuery, AppSettings.FullText cfg, IndexSearcher searcher) throws IOException {
        String[] snippets = snippets(candidates, keywordQuery, cfg, searcher);
        List<SearchHit> hits = new ArrayList<>(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            Candidate c = candidates.get(i);
            ChunkRecord k = c.chunk;
            hits.add(new SearchHit(i + 1, k.fileId(), k.path(), k.filename(), k.ext(), k.title(), k.section(), k.chunkIndex(), k.page(), k.pageEnd(),
                    k.text(), snippets[i], c.score(), c.fused.keywordRank, c.fused.keywordScore, c.fused.vectorRank,
                    c.fused.vectorScore, c.fused.score, c.rerankScore));
        }
        return hits;
    }

    /** Returns HTML in which everything but the highlight tags is escaped, since document text is untrusted. */
    private String[] snippets(List<Candidate> candidates, Query keywordQuery, AppSettings.FullText cfg, IndexSearcher searcher) throws IOException {
        String[] highlighted = new String[candidates.size()];
        if (keywordQuery != null && !candidates.isEmpty()) {
            // The highlighter requires its documents sorted by id, so map results back to rank order afterwards.
            Integer[] order = new Integer[candidates.size()];
            for (int i = 0; i < order.length; i++) {
                order[i] = i;
            }
            Arrays.sort(order, Comparator.comparingInt(i -> candidates.get(i).fused.doc));
            ScoreDoc[] docs = new ScoreDoc[order.length];
            for (int i = 0; i < order.length; i++) {
                docs[i] = new ScoreDoc(candidates.get(order[i]).fused.doc, 1);
            }
            UnifiedHighlighter highlighter = UnifiedHighlighter.builder(searcher, index.analyzer())
                    .withFormatter(new DefaultPassageFormatter("<mark>", "</mark>", " … ", true))
                    .withMaxLength(Integer.MAX_VALUE - 1)
                    .withMaxNoHighlightPassages(0)
                    .withBreakIterator(() -> LengthGoalBreakIterator.createClosestToLength(
                            BreakIterator.getSentenceInstance(Locale.ROOT), cfg.snippetChars, 0.5f))
                    .build();
            String[] out = highlighter.highlight(F.CONTENT, keywordQuery,
                    new TopDocs(new TotalHits(docs.length, TotalHits.Relation.EQUAL_TO), docs), cfg.snippetPassages);
            for (int i = 0; i < order.length; i++) {
                highlighted[order[i]] = out[i];
            }
        }
        for (int i = 0; i < highlighted.length; i++) {
            if (highlighted[i] == null) {
                String text = candidates.get(i).chunk.text();
                String preview = text.length() <= cfg.snippetChars ? text : text.substring(0, cfg.snippetChars) + " …";
                highlighted[i] = HtmlUtils.htmlEscape(preview);
            }
        }
        return highlighted;
    }
}
