package com.resolvedesk.incident;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.index.AnalyzerFactory;
import com.resolvedesk.ollama.OllamaClient;
import jakarta.annotation.PreDestroy;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.MultiTerms;
import org.apache.lucene.index.SegmentInfos;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.Terms;
import org.apache.lucene.index.TermsEnum;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.BytesRef;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * A small Lucene index of records with BM25 fields and one embedding each. The embedding settings are recorded in
 * the first commit, so later writes and queries always use the same vector space even if Settings change.
 */
abstract class LuceneStore {
    static final String VECTOR = "vector";
    private static final String COMMIT_SPEC = "spec";
    private static final String COMMIT_DIMENSIONS = "dimensions";

    protected final SettingsService settings;
    private final OllamaClient ollama;
    private final Path dir;
    private final String label;
    private final ReadWriteLock lock = new ReentrantReadWriteLock();

    private Directory directory;
    private IndexWriter writer;
    private SearcherManager searchers;
    private Analyzer analyzer;
    private volatile AppSettings.IndexSpec spec;
    private volatile int dimensions;

    protected LuceneStore(SettingsService settings, OllamaClient ollama, String dirName, String label) throws IOException {
        this.settings = settings;
        this.ollama = ollama;
        this.dir = settings.dataDir().resolve(dirName);
        this.label = label;
        openExisting();
    }

    public interface SearcherFunction<T> {
        T apply(IndexSearcher searcher) throws IOException;
    }

    /** The embedding settings the index was built with, or null before the first write. */
    public AppSettings.IndexSpec spec() {
        return spec;
    }

    public int dimensions() {
        return dimensions;
    }

    public Analyzer analyzer() {
        return analyzer;
    }

    /** The form metadata is compared in: trimmed, single-spaced, lowercase. */
    public static String key(String value) {
        return value == null ? null : value.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private void openExisting() throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Directory d = FSDirectory.open(dir)) {
            if (!DirectoryReader.indexExists(d)) {
                return;
            }
            Map<String, String> data = SegmentInfos.readLatestCommit(d).getUserData();
            if (data.containsKey(COMMIT_SPEC)) {
                openWriter(SettingsService.parseSpec(data.get(COMMIT_SPEC)), Integer.parseInt(data.get(COMMIT_DIMENSIONS)));
            }
        }
    }

    private void openWriter(AppSettings.IndexSpec s, int dims) throws IOException {
        analyzer = AnalyzerFactory.create(s);
        IndexWriterConfig config = new IndexWriterConfig(analyzer).setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND);
        directory = FSDirectory.open(dir);
        writer = new IndexWriter(directory, config);
        searchers = new SearcherManager(writer, null);
        spec = s;
        dimensions = dims;
    }

    private void activate(int dims) throws IOException {
        lock.writeLock().lock();
        try {
            if (spec != null) {
                return;
            }
            Files.createDirectories(dir);
            AppSettings.IndexSpec s = SettingsService.parseSpec(SettingsService.specJson(settings.get().index));
            openWriter(s, dims);
            writer.setLiveCommitData(Map.of(COMMIT_SPEC, SettingsService.specJson(s), COMMIT_DIMENSIONS,
                    Integer.toString(dims)).entrySet());
            writer.commit();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Embeds and writes records, replacing any with the same id. Returns how many were written. */
    protected <T> int write(List<T> items, Function<T, String> embedText, String idField, Function<T, String> id,
                            BiFunction<T, float[], Document> toDocument) {
        if (items.isEmpty()) {
            return 0;
        }
        int batch = settings.get().ingest.embedBatchSize;
        try {
            for (int from = 0; from < items.size(); from += batch) {
                List<T> part = items.subList(from, Math.min(from + batch, items.size()));
                // Embed with the spec the index was built with, so old and new vectors share one space.
                AppSettings.IndexSpec s = spec != null ? spec : settings.get().index;
                List<float[]> vectors = ollama.embed(s.embeddingModel,
                        part.stream().map(t -> s.documentPrefix + embedText.apply(t)).toList(), s.embedNumCtx);
                if (spec == null) {
                    activate(vectors.get(0).length);
                }
                lock.readLock().lock();
                try {
                    for (int i = 0; i < part.size(); i++) {
                        if (vectors.get(i).length != dimensions) {
                            throw new IllegalStateException("The embedding has " + vectors.get(i).length
                                    + " dimensions but the " + label + " index has " + dimensions + ".");
                        }
                        writer.updateDocument(new Term(idField, id.apply(part.get(i))), toDocument.apply(part.get(i), vectors.get(i)));
                    }
                } finally {
                    lock.readLock().unlock();
                }
            }
            lock.readLock().lock();
            try {
                writer.commit();
                searchers.maybeRefresh();
            } finally {
                lock.readLock().unlock();
            }
            return items.size();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public <T> T withSearcher(T whenEmpty, SearcherFunction<T> fn) {
        lock.readLock().lock();
        try {
            if (searchers == null) {
                return whenEmpty;
            }
            IndexSearcher shared = searchers.acquire();
            try {
                return fn.apply(new IndexSearcher(shared.getIndexReader()));
            } finally {
                searchers.release(shared);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Deletes every record. The next write rebuilds with the current embedding settings. */
    public void wipe() {
        lock.writeLock().lock();
        try {
            closeQuietly();
            spec = null;
            dimensions = 0;
            if (Files.isDirectory(dir)) {
                try (Stream<Path> walk = Files.walk(dir)) {
                    for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(p);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not delete the " + label + " index at " + dir, e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Distinct values of a metadata field, spelled as first written, for the form's suggestions. */
    protected static List<String> values(IndexSearcher s, String keyField, String storedField) throws IOException {
        List<String> out = new ArrayList<>();
        Terms terms = MultiTerms.getTerms(s.getIndexReader(), keyField);
        if (terms == null) {
            return out;
        }
        var stored = s.getIndexReader().storedFields();
        TermsEnum te = terms.iterator();
        BytesRef term;
        while ((term = te.next()) != null && out.size() < 500) {
            ScoreDoc[] hit = s.search(new TermQuery(new Term(keyField, BytesRef.deepCopyOf(term))), 1).scoreDocs;
            if (hit.length > 0) {
                out.add(stored.document(hit[0].doc).get(storedField));
            }
        }
        out.sort(String.CASE_INSENSITIVE_ORDER);
        return out;
    }

    private void closeQuietly() {
        try {
            if (searchers != null) {
                searchers.close();
                writer.close();
                directory.close();
            }
        } catch (IOException ignored) {
            // The files are being deleted or the app is stopping, so there is nothing useful to do.
        }
        searchers = null;
        writer = null;
        directory = null;
    }

    @PreDestroy
    public void close() {
        lock.writeLock().lock();
        try {
            closeQuietly();
        } finally {
            lock.writeLock().unlock();
        }
    }
}
