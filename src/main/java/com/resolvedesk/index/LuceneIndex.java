package com.resolvedesk.index;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import jakarta.annotation.PreDestroy;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.codecs.Codec;
import org.apache.lucene.codecs.KnnVectorsFormat;
import org.apache.lucene.codecs.lucene912.Lucene912Codec;
import org.apache.lucene.codecs.lucene99.Lucene99HnswScalarQuantizedVectorsFormat;
import org.apache.lucene.codecs.lucene99.Lucene99HnswVectorsFormat;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.IntField;
import org.apache.lucene.document.KnnFloatVectorField;
import org.apache.lucene.document.SortedDocValuesField;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.MultiTerms;
import org.apache.lucene.index.SegmentInfos;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.Terms;
import org.apache.lucene.index.TermsEnum;
import org.apache.lucene.index.VectorSimilarityFunction;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.search.Sort;
import org.apache.lucene.search.SortField;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.WildcardQuery;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.BytesRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;

/**
 * One Lucene index holds BM25 text, HNSW vectors and per-file bookkeeping. A file's chunks and its record are
 * written in a single atomic update, so a crash mid-ingest can never leave a file half-indexed or marked done early.
 */
@Component
public class LuceneIndex {
    private static final Logger log = LoggerFactory.getLogger(LuceneIndex.class);
    private static final String COMMIT_SPEC = "spec";
    private static final String COMMIT_DIMENSIONS = "dimensions";
    public static final int MAX_DIMENSIONS = 1024;

    private final SettingsService settings;
    private final Path indexDir;
    private final ReadWriteLock lock = new ReentrantReadWriteLock();

    private Directory directory;
    private IndexWriter writer;
    private SearcherManager searchers;
    private Analyzer analyzer;
    private volatile AppSettings.IndexSpec activeSpec;
    private volatile int dimensions;

    public LuceneIndex(SettingsService settings) throws IOException {
        this.settings = settings;
        this.indexDir = settings.dataDir().resolve("index");
        removeLeftovers();
        openExisting();
    }

    public interface SearcherFunction<T> {
        T apply(IndexSearcher searcher) throws IOException;
    }

    public record Stats(long chunks, long files, long indexed, long empty, long failed, long diskBytes,
                        Map<String, Integer> extensions) {}

    public record FilePage(long total, List<FileRecord> files) {}

    /** The spec the index was built with, or null if nothing has been indexed yet. */
    public AppSettings.IndexSpec activeSpec() {
        return activeSpec;
    }

    public int dimensions() {
        return dimensions;
    }

    public Analyzer analyzer() {
        return analyzer;
    }

    public boolean isOpen() {
        return activeSpec != null;
    }

    private void removeLeftovers() throws IOException {
        try (Stream<Path> entries = Files.list(settings.dataDir())) {
            for (Path p : entries.filter(e -> e.getFileName().toString().startsWith("index.old-")).toList()) {
                deleteRecursively(p);
            }
        }
    }

    private void openExisting() throws IOException {
        if (!Files.isDirectory(indexDir)) {
            return;
        }
        try (Directory d = FSDirectory.open(indexDir)) {
            if (!DirectoryReader.indexExists(d)) {
                return;
            }
            Map<String, String> data = SegmentInfos.readLatestCommit(d).getUserData();
            if (!data.containsKey(COMMIT_SPEC)) {
                return;
            }
            openWriter(SettingsService.parseSpec(data.get(COMMIT_SPEC)), Integer.parseInt(data.get(COMMIT_DIMENSIONS)));
        }
    }

    /** Creates the index for a spec and embedding size. A no-op if it is already open. */
    public void activate(AppSettings.IndexSpec spec, int dims) {
        lock.writeLock().lock();
        try {
            if (activeSpec != null) {
                return;
            }
            Files.createDirectories(indexDir);
            // A private copy, so the record of how this index was built can't change along with the live settings.
            openWriter(SettingsService.parseSpec(SettingsService.specJson(spec)), dims);
            writer.setLiveCommitData(Map.of(
                    COMMIT_SPEC, SettingsService.specJson(spec),
                    COMMIT_DIMENSIONS, Integer.toString(dims)).entrySet());
            writer.commit();
            searchers.maybeRefresh();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not create the index at " + indexDir, e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void openWriter(AppSettings.IndexSpec spec, int dims) throws IOException {
        analyzer = AnalyzerFactory.create(spec);
        IndexWriterConfig config = new IndexWriterConfig(analyzer);
        config.setCodec(codec(spec));
        config.setRAMBufferSizeMB(settings.get().ingest.ramBufferMb);
        config.setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND);
        directory = FSDirectory.open(indexDir);
        writer = new IndexWriter(directory, config);
        searchers = new SearcherManager(writer, null);
        activeSpec = spec;
        dimensions = dims;
    }

    private static Codec codec(AppSettings.IndexSpec spec) {
        KnnVectorsFormat format = switch (spec.quantization) {
            case NONE -> new Lucene99HnswVectorsFormat(spec.hnswM, spec.hnswEfConstruction);
            case INT7 -> new Lucene99HnswScalarQuantizedVectorsFormat(spec.hnswM, spec.hnswEfConstruction, 1, 7, false, null, null);
            case INT4 -> new Lucene99HnswScalarQuantizedVectorsFormat(spec.hnswM, spec.hnswEfConstruction, 1, 4, false, null, null);
        };
        // Parameters are recorded per field, so the index reopens without any custom codec registered via SPI.
        return new Lucene912Codec() {
            @Override
            public KnnVectorsFormat getKnnVectorsFormatForField(String field) {
                return format;
            }
        };
    }

    /** Discards the whole index. The rename is atomic, so a crash here leaves either the old index or none. */
    public void wipe() {
        lock.writeLock().lock();
        try {
            closeQuietly();
            activeSpec = null;
            dimensions = 0;
            if (Files.isDirectory(indexDir)) {
                Path old = indexDir.resolveSibling("index.old-" + System.currentTimeMillis());
                Files.move(indexDir, old);
                deleteRecursively(old);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not delete the index at " + indexDir, e);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void writeFile(FileRecord record, List<Document> chunkDocs) {
        lock.readLock().lock();
        try {
            List<Document> block = new ArrayList<>(chunkDocs.size() + 1);
            block.addAll(chunkDocs);
            block.add(fileDocument(record));
            writer.updateDocuments(new Term(F.FILE_ID, record.id()), block);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            lock.readLock().unlock();
        }
    }

    public void deleteFile(String fileId) {
        lock.readLock().lock();
        try {
            writer.deleteDocuments(new Term(F.FILE_ID, fileId));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            lock.readLock().unlock();
        }
    }

    public void commit() {
        lock.readLock().lock();
        try {
            if (writer != null) {
                writer.commit();
                searchers.maybeRefresh();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            lock.readLock().unlock();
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
                // A private searcher lets each query set its own BM25 parameters without affecting others.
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

    public static Document chunkDocument(FileRecord file, String filename, String title, String section, int index,
                                         int page, int pageEnd, int start, int end, String text, String hash, float[] vector) {
        Document d = new Document();
        d.add(new StringField(F.KIND, F.KIND_CHUNK, Field.Store.NO));
        d.add(new StringField(F.FILE_ID, file.id(), Field.Store.YES));
        d.add(new StringField(F.PATH, file.path(), Field.Store.YES));
        d.add(new StringField(F.EXT, file.ext(), Field.Store.YES));
        d.add(new TextField(F.FILENAME, filename, Field.Store.YES));
        if (title != null) {
            d.add(new TextField(F.TITLE, title, Field.Store.YES));
        }
        if (section != null) {
            d.add(new StoredField(F.SECTION, section));
        }
        d.add(new TextField(F.CONTENT, text, Field.Store.YES));
        d.add(new IntField(F.CHUNK_INDEX, index, Field.Store.YES));
        d.add(new StoredField(F.PAGE, page));
        d.add(new StoredField(F.PAGE_END, pageEnd));
        d.add(new StoredField(F.START, start));
        d.add(new StoredField(F.END, end));
        d.add(new StoredField(F.HASH, hash));
        d.add(new KnnFloatVectorField(F.VECTOR, vector, VectorSimilarityFunction.COSINE));
        return d;
    }

    private static Document fileDocument(FileRecord r) {
        Document d = new Document();
        d.add(new StringField(F.KIND, F.KIND_FILE, Field.Store.NO));
        d.add(new StringField(F.FILE_ID, r.id(), Field.Store.YES));
        d.add(new StoredField(F.F_PATH, r.path()));
        d.add(new StringField(F.F_PATH_LC, r.path().toLowerCase(Locale.ROOT), Field.Store.NO));
        d.add(new SortedDocValuesField(F.F_PATH, new BytesRef(r.path())));
        d.add(new StringField(F.F_EXT, r.ext(), Field.Store.YES));
        d.add(new StoredField(F.F_SIZE, r.size()));
        d.add(new StoredField(F.F_MTIME, r.mtime()));
        d.add(new StringField(F.F_STATUS, r.status().name(), Field.Store.YES));
        if (r.error() != null) {
            d.add(new StoredField(F.F_ERROR, r.error()));
        }
        d.add(new StoredField(F.F_CHUNKS, r.chunks()));
        d.add(new StoredField(F.F_CHARS, r.chars()));
        d.add(new StoredField(F.F_PAGES, r.pages()));
        d.add(new StoredField(F.F_TRUNCATED, r.truncated() ? 1 : 0));
        d.add(new StoredField(F.F_INDEXED_AT, r.indexedAt()));
        return d;
    }

    private static FileRecord toFileRecord(Document d) {
        return new FileRecord(d.get(F.FILE_ID), d.get(F.F_PATH), d.get(F.F_EXT),
                d.getField(F.F_SIZE).numericValue().longValue(),
                d.getField(F.F_MTIME).numericValue().longValue(),
                FileRecord.Status.valueOf(d.get(F.F_STATUS)), d.get(F.F_ERROR),
                d.getField(F.F_CHUNKS).numericValue().intValue(),
                d.getField(F.F_CHARS).numericValue().longValue(),
                d.getField(F.F_PAGES).numericValue().intValue(),
                d.getField(F.F_TRUNCATED).numericValue().intValue() == 1,
                d.getField(F.F_INDEXED_AT).numericValue().longValue());
    }

    public static ChunkRecord toChunkRecord(int doc, Document d) {
        return new ChunkRecord(doc, d.get(F.FILE_ID), d.get(F.PATH), d.get(F.FILENAME), d.get(F.EXT), d.get(F.TITLE),
                d.get(F.SECTION), d.getField(F.CHUNK_INDEX).numericValue().intValue(),
                d.getField(F.PAGE).numericValue().intValue(),
                d.getField(F.PAGE_END).numericValue().intValue(),
                d.getField(F.START).numericValue().intValue(),
                d.getField(F.END).numericValue().intValue(),
                d.get(F.CONTENT), d.get(F.HASH));
    }

    public Map<String, FileRecord> allFiles() {
        return withSearcher(Map.of(), s -> {
            Query q = new TermQuery(new Term(F.KIND, F.KIND_FILE));
            int total = s.count(q);
            Map<String, FileRecord> files = new LinkedHashMap<>();
            if (total == 0) {
                return files;
            }
            var stored = s.getIndexReader().storedFields();
            for (ScoreDoc sd : s.search(q, total).scoreDocs) {
                FileRecord r = toFileRecord(stored.document(sd.doc));
                files.put(r.id(), r);
            }
            return files;
        });
    }

    public FileRecord file(String id) {
        return withSearcher(null, s -> {
            BooleanQuery q = new BooleanQuery.Builder()
                    .add(new TermQuery(new Term(F.KIND, F.KIND_FILE)), BooleanClause.Occur.FILTER)
                    .add(new TermQuery(new Term(F.FILE_ID, id)), BooleanClause.Occur.FILTER)
                    .build();
            ScoreDoc[] hits = s.search(q, 1).scoreDocs;
            return hits.length == 0 ? null : toFileRecord(s.getIndexReader().storedFields().document(hits[0].doc));
        });
    }

    public FilePage listFiles(String text, FileRecord.Status status, int offset, int limit) {
        return withSearcher(new FilePage(0, List.of()), s -> {
            BooleanQuery.Builder b = new BooleanQuery.Builder()
                    .add(new TermQuery(new Term(F.KIND, F.KIND_FILE)), BooleanClause.Occur.FILTER);
            if (status != null) {
                b.add(new TermQuery(new Term(F.F_STATUS, status.name())), BooleanClause.Occur.FILTER);
            }
            if (text != null && !text.isBlank()) {
                String escaped = text.trim().toLowerCase(Locale.ROOT).replaceAll("([*?\\\\])", "\\\\$1");
                b.add(new WildcardQuery(new Term(F.F_PATH_LC, "*" + escaped + "*")), BooleanClause.Occur.FILTER);
            }
            Query q = b.build();
            long total = s.count(q);
            if (total == 0) {
                return new FilePage(0, List.of());
            }
            ScoreDoc[] hits = s.search(q, offset + limit, new Sort(new SortField(F.F_PATH, SortField.Type.STRING))).scoreDocs;
            var stored = s.getIndexReader().storedFields();
            List<FileRecord> files = new ArrayList<>();
            for (int i = offset; i < hits.length; i++) {
                files.add(toFileRecord(stored.document(hits[i].doc)));
            }
            return new FilePage(total, files);
        });
    }

    public List<ChunkRecord> chunksInRange(String fileId, int from, int to) {
        return withSearcher(List.of(), s -> {
            BooleanQuery q = new BooleanQuery.Builder()
                    .add(new TermQuery(new Term(F.FILE_ID, fileId)), BooleanClause.Occur.FILTER)
                    .add(IntField.newRangeQuery(F.CHUNK_INDEX, from, to), BooleanClause.Occur.FILTER)
                    .build();
            var stored = s.getIndexReader().storedFields();
            List<ChunkRecord> chunks = new ArrayList<>();
            for (ScoreDoc sd : s.search(q, to - from + 1).scoreDocs) {
                chunks.add(toChunkRecord(sd.doc, stored.document(sd.doc)));
            }
            chunks.sort(Comparator.comparingInt(ChunkRecord::chunkIndex));
            return chunks;
        });
    }

    public Stats stats() {
        Stats empty = new Stats(0, 0, 0, 0, 0, 0, Map.of());
        return withSearcher(empty, s -> {
            Map<String, Integer> extensions = new LinkedHashMap<>();
            Terms terms = MultiTerms.getTerms(s.getIndexReader(), F.F_EXT);
            if (terms != null) {
                TermsEnum te = terms.iterator();
                BytesRef term;
                while ((term = te.next()) != null) {
                    String ext = term.utf8ToString();
                    int count = s.count(new TermQuery(new Term(F.F_EXT, ext)));
                    if (count > 0) {
                        extensions.put(ext, count);
                    }
                }
            }
            return new Stats(
                    s.count(new TermQuery(new Term(F.KIND, F.KIND_CHUNK))),
                    s.count(new TermQuery(new Term(F.KIND, F.KIND_FILE))),
                    s.count(new TermQuery(new Term(F.F_STATUS, FileRecord.Status.INDEXED.name()))),
                    s.count(new TermQuery(new Term(F.F_STATUS, FileRecord.Status.EMPTY.name()))),
                    s.count(new TermQuery(new Term(F.F_STATUS, FileRecord.Status.FAILED.name()))),
                    diskBytes(), extensions);
        });
    }

    private long diskBytes() throws IOException {
        long total = 0;
        for (String f : directory.listAll()) {
            try {
                total += directory.fileLength(f);
            } catch (IOException ignored) {
                // A merge can remove a file between listing and measuring it.
            }
        }
        return total;
    }


    private void closeQuietly() {
        try {
            if (searchers != null) {
                searchers.close();
            }
            if (writer != null) {
                writer.close();
            }
            if (directory != null) {
                directory.close();
            }
        } catch (IOException e) {
            log.warn("Error closing the index", e);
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

    private static void deleteRecursively(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

}
