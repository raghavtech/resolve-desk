package com.resolvedesk.incident;

import com.resolvedesk.config.SettingsService;
import com.resolvedesk.ollama.OllamaClient;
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
import org.apache.lucene.search.FieldExistsQuery;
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
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Knowledge articles, in their own index so replacing the ticket data never touches them. */
@Component
public class KnowledgeIndex extends LuceneStore {
    static final String NUMBER = "number";
    static final String CATEGORY = "category";
    static final String STATE = "state";
    static final String ACTIVE = "active";
    /** "1" when published and active. The valid-to date is a separate range check, since it expires by itself. */
    static final String PUBLISHED_ACTIVE = "published_active";
    static final String TITLE = "title";
    static final String SYMPTOMS = "symptoms";
    static final String CAUSE = "cause";
    static final String STEPS = "steps";
    static final String KEYWORDS = "keywords";
    static final String PRODUCT = "product";
    static final String LOCATION = "location";
    static final String PRODUCT_KEY = "product_key";
    static final String LOCATION_KEY = "location_key";
    static final String AUTHOR = "author";
    static final String SOURCES = "sources";
    static final String CREATED = "created";
    static final String UPDATED = "updated";
    static final String PUBLISHED = "published";
    static final String VALID_TO = "valid_to";

    private int lastNumber = -1;
    /** Whether every stored number has been read; see nextNumber. */
    private boolean scanned;

    public KnowledgeIndex(SettingsService settings, OllamaClient ollama) throws IOException {
        super(settings, ollama, "knowledge", "knowledge");
    }

    public record Stats(long total, long usable, Map<String, Long> byState, Map<String, Long> byCategory,
                        List<String> products) {}

    public record Page(long total, List<Article> articles) {}

    public int upsert(List<Article> articles) {
        int written = write(articles, Article::problemText, NUMBER, Article::number, KnowledgeIndex::toDocument);
        articles.forEach(a -> noteNumber(a.number()));
        return written;
    }

    @Override
    public void wipe() {
        super.wipe();
        synchronized (this) {
            lastNumber = -1;
            scanned = false;
        }
    }

    /** Filters to articles search may use at {@code now}: published, active and not expired. */
    static Query usable(Instant now) {
        Query notExpired = new BooleanQuery.Builder()
                .add(new BooleanQuery.Builder()
                        .add(new MatchAllDocsQuery(), BooleanClause.Occur.FILTER)
                        .add(new FieldExistsQuery(VALID_TO), BooleanClause.Occur.MUST_NOT).build(), BooleanClause.Occur.SHOULD)
                .add(LongField.newRangeQuery(VALID_TO, now.toEpochMilli() + 1, Long.MAX_VALUE), BooleanClause.Occur.SHOULD)
                .build();
        return new BooleanQuery.Builder()
                .add(new TermQuery(new Term(PUBLISHED_ACTIVE, "1")), BooleanClause.Occur.FILTER)
                .add(notExpired, BooleanClause.Occur.FILTER)
                .build();
    }

    public synchronized String nextNumber() {
        // A flag, not lastNumber < 0: writes note their numbers too, and an update before the first new article
        // must not skip reading the rest.
        if (!scanned) {
            scanned = true;
            lastNumber = Math.max(lastNumber, 10000);
            withSearcher(null, s -> {
                int total = s.count(new MatchAllDocsQuery());
                if (total > 0) {
                    var stored = s.getIndexReader().storedFields();
                    for (ScoreDoc sd : s.search(new MatchAllDocsQuery(), total).scoreDocs) {
                        noteNumber(stored.document(sd.doc).get(NUMBER));
                    }
                }
                return null;
            });
        }
        lastNumber = Math.max(lastNumber, 10000) + 1;
        return Article.PREFIX + String.format(Locale.ROOT, "%07d", lastNumber);
    }

    private synchronized void noteNumber(String number) {
        if (number.startsWith(Article.PREFIX) && number.substring(Article.PREFIX.length()).matches("\\d{1,9}")) {
            lastNumber = Math.max(lastNumber, Integer.parseInt(number.substring(Article.PREFIX.length())));
        }
    }

    public Article get(String number) {
        return withSearcher(null, s -> {
            ScoreDoc[] hits = s.search(new TermQuery(new Term(NUMBER, number)), 1).scoreDocs;
            return hits.length == 0 ? null : toArticle(s.getIndexReader().storedFields().document(hits[0].doc));
        });
    }

    /** Most recently updated first. Null filters match everything. */
    public Page list(Ticket.Category category, Article.State state, int offset, int limit) {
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
            ScoreDoc[] hits = s.search(q, offset + limit, new Sort(new SortedNumericSortField(UPDATED, SortField.Type.LONG, true))).scoreDocs;
            var stored = s.getIndexReader().storedFields();
            List<Article> out = new ArrayList<>();
            for (int i = offset; i < hits.length; i++) {
                out.add(toArticle(stored.document(hits[i].doc)));
            }
            return new Page(total, out);
        });
    }

    public Stats stats(Instant now) {
        return withSearcher(new Stats(0, 0, Map.of(), Map.of(), List.of()), s -> {
            Map<String, Long> byState = new HashMap<>();
            for (Article.State st : Article.State.values()) {
                byState.put(st.name(), (long) s.count(new TermQuery(new Term(STATE, st.name()))));
            }
            Map<String, Long> byCategory = new HashMap<>();
            for (Ticket.Category c : Ticket.Category.values()) {
                byCategory.put(c.name(), (long) s.count(new TermQuery(new Term(CATEGORY, c.name()))));
            }
            return new Stats(s.count(new MatchAllDocsQuery()), s.count(usable(now)), byState, byCategory,
                    values(s, PRODUCT_KEY, PRODUCT));
        });
    }

    private static Document toDocument(Article a, float[] vector) {
        Document d = new Document();
        d.add(new StringField(NUMBER, a.number(), Field.Store.YES));
        d.add(new StringField(CATEGORY, a.category().name(), Field.Store.YES));
        d.add(new StringField(STATE, a.state().name(), Field.Store.YES));
        d.add(new StringField(ACTIVE, a.active() ? "1" : "0", Field.Store.YES));
        d.add(new StringField(PUBLISHED_ACTIVE, a.publishedAndActive() ? "1" : "0", Field.Store.NO));
        d.add(new TextField(TITLE, a.title(), Field.Store.YES));
        if (a.symptoms() != null) {
            d.add(new TextField(SYMPTOMS, a.symptoms(), Field.Store.YES));
        }
        if (a.cause() != null) {
            d.add(new StoredField(CAUSE, a.cause()));
        }
        d.add(new TextField(STEPS, a.steps(), Field.Store.YES));
        if (a.keywords() != null && !a.keywords().isEmpty()) {
            d.add(new TextField(KEYWORDS, String.join("\n", a.keywords()), Field.Store.YES));
        }
        if (a.product() != null) {
            d.add(new StoredField(PRODUCT, a.product()));
            d.add(new StringField(PRODUCT_KEY, key(a.product()), Field.Store.NO));
        }
        if (a.location() != null) {
            d.add(new StoredField(LOCATION, a.location()));
            d.add(new StringField(LOCATION_KEY, key(a.location()), Field.Store.NO));
        }
        if (a.author() != null) {
            d.add(new StoredField(AUTHOR, a.author()));
        }
        if (a.sourceIncidents() != null && !a.sourceIncidents().isEmpty()) {
            d.add(new StoredField(SOURCES, String.join(",", a.sourceIncidents())));
        }
        d.add(new LongField(CREATED, a.createdAt().toEpochMilli(), Field.Store.YES));
        d.add(new LongField(UPDATED, a.updatedAt().toEpochMilli(), Field.Store.YES));
        if (a.publishedAt() != null) {
            d.add(new LongField(PUBLISHED, a.publishedAt().toEpochMilli(), Field.Store.YES));
        }
        if (a.validTo() != null) {
            d.add(new LongField(VALID_TO, a.validTo().toEpochMilli(), Field.Store.YES));
        }
        d.add(new KnnFloatVectorField(VECTOR, vector, VectorSimilarityFunction.COSINE));
        return d;
    }

    static Article toArticle(Document d) {
        String keywords = d.get(KEYWORDS);
        String sources = d.get(SOURCES);
        return new Article(d.get(NUMBER), Ticket.Category.valueOf(d.get(CATEGORY)), Article.State.valueOf(d.get(STATE)),
                "1".equals(d.get(ACTIVE)), d.get(TITLE), d.get(SYMPTOMS), d.get(CAUSE), d.get(STEPS),
                keywords == null ? List.of() : Arrays.asList(keywords.split("\n")), d.get(PRODUCT), d.get(LOCATION),
                d.get(AUTHOR), sources == null ? List.of() : Arrays.asList(sources.split(",")),
                instant(d, CREATED), instant(d, UPDATED), instant(d, PUBLISHED), instant(d, VALID_TO));
    }

    private static Instant instant(Document d, String field) {
        var f = d.getField(field);
        return f == null ? null : Instant.ofEpochMilli(f.numericValue().longValue());
    }
}
