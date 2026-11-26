package com.ragsearch.incident;

import com.ragsearch.config.SettingsService;
import com.ragsearch.ollama.OllamaClient;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.KnnFloatVectorField;
import org.apache.lucene.document.LongField;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.VectorSimilarityFunction;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.Sort;
import org.apache.lucene.search.SortField;
import org.apache.lucene.search.SortedNumericSortField;
import org.apache.lucene.search.TermQuery;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One Lucene document per ticket: BM25 text fields, an HNSW vector of the problem text, and dates for recency.
 * It lives apart from the document index, so importing tickets never triggers or blocks a document reindex.
 */
@Component
public class IncidentIndex extends LuceneStore {
    static final String NUMBER = "number";
    static final String CATEGORY = "category";
    static final String STATE = "state";
    static final String SEARCHABLE = "searchable";
    static final String SHORT = "short";
    static final String DESCRIPTION = "description";
    static final String RESOLUTION = "resolution";
    static final String GROUP = "group";
    static final String REQUESTER = "requester";
    static final String PRODUCT = "product";
    static final String LOCATION = "location";
    /** Lowercase keyword copies used for metadata filtering and boosting. */
    static final String GROUP_KEY = "group_key";
    static final String PRODUCT_KEY = "product_key";
    static final String LOCATION_KEY = "location_key";
    static final String OPENED = "opened";
    static final String RESOLVED = "resolved";

    private final Map<Ticket.Category, Integer> lastNumber = new EnumMap<>(Ticket.Category.class);

    public IncidentIndex(SettingsService settings, OllamaClient ollama) throws IOException {
        super(settings, ollama, "incidents", "incident");
    }

    public record Stats(long total, long searchable, Map<String, Long> byCategory, Map<String, Long> byState,
                        Instant oldestResolved, Instant newestResolved, String embeddingModel,
                        List<String> products, List<String> locations, List<String> groups) {}

    public record Page(long total, List<Ticket> tickets) {}

    /** Embeds and writes tickets, replacing any with the same number. Returns how many were written. */
    public int upsert(List<Ticket> tickets) {
        int written = write(tickets, Ticket::problemText, NUMBER, Ticket::number, IncidentIndex::toDocument);
        // After the index lock is released, for the same lock order as nextNumber.
        tickets.forEach(t -> noteNumber(t.number()));
        return written;
    }

    @Override
    public void wipe() {
        super.wipe();
        // Outside the index lock: nextNumber takes this monitor first and the lock second, so the order must match.
        synchronized (this) {
            lastNumber.clear();
        }
    }

    /** Hands out the next free number for a category, like INC0010043. */
    public synchronized String nextNumber(Ticket.Category category) {
        if (lastNumber.isEmpty()) {
            withSearcher(null, s -> {
                var stored = s.getIndexReader().storedFields();
                int total = s.count(new MatchAllDocsQuery());
                if (total > 0) {
                    for (ScoreDoc sd : s.search(new MatchAllDocsQuery(), total).scoreDocs) {
                        noteNumber(stored.document(sd.doc).get(NUMBER));
                    }
                }
                return null;
            });
        }
        int next = Math.max(lastNumber.getOrDefault(category, 10000), 10000) + 1;
        lastNumber.put(category, next);
        return category.prefix + String.format(Locale.ROOT, "%07d", next);
    }

    private synchronized void noteNumber(String number) {
        for (Ticket.Category c : Ticket.Category.values()) {
            if (number.startsWith(c.prefix) && number.substring(c.prefix.length()).matches("\\d{1,9}")) {
                // Imported numbers in another format, like "CSX12", are kept but don't affect numbering.
                lastNumber.merge(c, Integer.parseInt(number.substring(c.prefix.length())), Math::max);
            }
        }
    }

    public Ticket get(String number) {
        return withSearcher(null, s -> {
            ScoreDoc[] hits = s.search(new TermQuery(new Term(NUMBER, number)), 1).scoreDocs;
            return hits.length == 0 ? null : toTicket(s.getIndexReader().storedFields().document(hits[0].doc));
        });
    }

    /** Newest first. Null filters match everything. */
    public Page list(Ticket.Category category, Ticket.State state, int offset, int limit) {
        return withSearcher(new Page(0, List.of()), s -> {
            BooleanQuery.Builder b = new BooleanQuery.Builder().add(new MatchAllDocsQuery(), BooleanClause.Occur.FILTER);
            if (category != null) {
                b.add(new TermQuery(new Term(CATEGORY, category.name())), BooleanClause.Occur.FILTER);
            }
            if (state != null) {
                b.add(new TermQuery(new Term(STATE, state.name())), BooleanClause.Occur.FILTER);
            }
            Query q = b.build();
            long total = s.count(q);
            if (total == 0) {
                return new Page(0, List.of());
            }
            Sort newest = new Sort(new SortedNumericSortField(OPENED, SortField.Type.LONG, true));
            ScoreDoc[] hits = s.search(q, offset + limit, newest).scoreDocs;
            var stored = s.getIndexReader().storedFields();
            List<Ticket> out = new ArrayList<>();
            for (int i = offset; i < hits.length; i++) {
                out.add(toTicket(stored.document(hits[i].doc)));
            }
            return new Page(total, out);
        });
    }

    public Stats stats() {
        var s0 = spec();
        Stats empty = new Stats(0, 0, Map.of(), Map.of(), null, null, null, List.of(), List.of(), List.of());
        return withSearcher(empty, s -> {
            Map<String, Long> byCategory = new HashMap<>();
            for (Ticket.Category c : Ticket.Category.values()) {
                byCategory.put(c.name(), (long) s.count(new TermQuery(new Term(CATEGORY, c.name()))));
            }
            Map<String, Long> byState = new HashMap<>();
            for (Ticket.State st : Ticket.State.values()) {
                byState.put(st.name(), (long) s.count(new TermQuery(new Term(STATE, st.name()))));
            }
            Query searchable = new TermQuery(new Term(SEARCHABLE, "1"));
            Instant oldest = null;
            Instant newest = null;
            var stored = s.getIndexReader().storedFields();
            for (boolean desc : new boolean[] {false, true}) {
                ScoreDoc[] hit = s.search(searchable, 1, new Sort(new SortedNumericSortField(RESOLVED, SortField.Type.LONG, desc))).scoreDocs;
                if (hit.length > 0) {
                    Instant at = Instant.ofEpochMilli(stored.document(hit[0].doc).getField(RESOLVED).numericValue().longValue());
                    if (desc) {
                        newest = at;
                    } else {
                        oldest = at;
                    }
                }
            }
            return new Stats(s.count(new MatchAllDocsQuery()), s.count(searchable), byCategory, byState, oldest, newest,
                    s0 == null ? null : s0.embeddingModel, values(s, PRODUCT_KEY, PRODUCT), values(s, LOCATION_KEY, LOCATION),
                    values(s, GROUP_KEY, GROUP));
        });
    }

    private static Document toDocument(Ticket t, float[] vector) {
        Document d = new Document();
        d.add(new StringField(NUMBER, t.number(), Field.Store.YES));
        d.add(new StringField(CATEGORY, t.category().name(), Field.Store.YES));
        d.add(new StringField(STATE, t.state().name(), Field.Store.YES));
        d.add(new StringField(SEARCHABLE, t.searchable() ? "1" : "0", Field.Store.NO));
        d.add(new TextField(SHORT, t.shortDescription(), Field.Store.YES));
        if (t.description() != null) {
            d.add(new TextField(DESCRIPTION, t.description(), Field.Store.YES));
        }
        if (t.resolution() != null) {
            d.add(new TextField(RESOLUTION, t.resolution(), Field.Store.YES));
        }
        if (t.assignmentGroup() != null) {
            d.add(new StoredField(GROUP, t.assignmentGroup()));
            d.add(new StringField(GROUP_KEY, key(t.assignmentGroup()), Field.Store.NO));
        }
        if (t.product() != null) {
            d.add(new StoredField(PRODUCT, t.product()));
            d.add(new StringField(PRODUCT_KEY, key(t.product()), Field.Store.NO));
        }
        if (t.location() != null) {
            d.add(new StoredField(LOCATION, t.location()));
            d.add(new StringField(LOCATION_KEY, key(t.location()), Field.Store.NO));
        }
        if (t.requester() != null) {
            d.add(new StoredField(REQUESTER, t.requester()));
        }
        d.add(new LongField(OPENED, t.openedAt().toEpochMilli(), Field.Store.YES));
        if (t.resolvedAt() != null) {
            d.add(new LongField(RESOLVED, t.resolvedAt().toEpochMilli(), Field.Store.YES));
        }
        d.add(new KnnFloatVectorField(VECTOR, vector, VectorSimilarityFunction.COSINE));
        return d;
    }

    static Ticket toTicket(Document d) {
        var resolved = d.getField(RESOLVED);
        return new Ticket(d.get(NUMBER), Ticket.Category.valueOf(d.get(CATEGORY)), Ticket.State.valueOf(d.get(STATE)),
                d.get(SHORT), d.get(DESCRIPTION), d.get(RESOLUTION), d.get(GROUP), d.get(PRODUCT), d.get(LOCATION),
                d.get(REQUESTER),
                Instant.ofEpochMilli(d.getField(OPENED).numericValue().longValue()),
                resolved == null ? null : Instant.ofEpochMilli(resolved.numericValue().longValue()));
    }
}
