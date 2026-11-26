package com.resolvedesk.ingest;

import com.resolvedesk.chunk.Chunk;
import com.resolvedesk.chunk.Chunker;
import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.index.FileRecord;
import com.resolvedesk.index.LuceneIndex;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.parse.DocumentParser;
import com.resolvedesk.parse.ParsedDocument;
import jakarta.annotation.PreDestroy;
import org.apache.lucene.document.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class IngestService {
    private static final Logger log = LoggerFactory.getLogger(IngestService.class);
    private static final int MAX_RECENT_ERRORS = 50;
    // Several files failing to embed in a row points at Ollama rather than the files. Stop instead of marking the corpus failed.
    private static final int MAX_CONSECUTIVE_EMBED_FAILURES = 5;

    private final SettingsService settings;
    private final LuceneIndex index;
    private final OllamaClient ollama;
    private final DocumentParser parser;
    private final Object lifecycle = new Object();

    private volatile Job job;
    private volatile IngestStatus last = new IngestStatus(IngestStatus.State.IDLE, null, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, List.of(), List.of());

    public IngestService(SettingsService settings, LuceneIndex index, OllamaClient ollama, DocumentParser parser) {
        this.settings = settings;
        this.index = index;
        this.ollama = ollama;
        this.parser = parser;
    }

    public static class ConflictException extends RuntimeException {
        public ConflictException(String message) {
            super(message);
        }
    }

    public boolean reindexRequired() {
        AppSettings.IndexSpec active = index.activeSpec();
        return active != null && !SettingsService.specJson(active).equals(SettingsService.specJson(settings.get().index));
    }

    public IngestStatus status() {
        Job j = job;
        return j != null ? j.snapshot() : last;
    }

    public void start(boolean retryFailed) {
        if (reindexRequired()) {
            throw new ConflictException("Index settings have changed. Reindex, or revert the settings, before scanning so old and new vectors don't get mixed.");
        }
        launch(retryFailed, false);
    }

    public void reindex() {
        launch(false, true);
    }

    private void launch(boolean retryFailed, boolean wipeFirst) {
        synchronized (lifecycle) {
            if (job != null) {
                throw new ConflictException("An ingest job is already running.");
            }
            Job j = new Job(settings.get(), retryFailed, wipeFirst);
            job = j;
            Thread t = new Thread(j, "ingest-job");
            t.setDaemon(true);
            j.thread = t;
            t.start();
        }
    }

    public void cancel() {
        Job j = job;
        if (j != null) {
            j.cancel();
        }
    }

    @PreDestroy
    public void shutdown() throws InterruptedException {
        Job j = job;
        if (j != null) {
            j.cancel();
            j.thread.join(TimeUnit.SECONDS.toMillis(30));
        }
    }

    public static String fileId(String path) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(path.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String contentHash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Candidate(Path path, String root, long size, long mtime) {}

    private final class Job implements Runnable {
        private final AppSettings cfg;
        private final boolean retryFailed;
        private final boolean wipeFirst;
        private final long startedAt = System.currentTimeMillis();
        private final Set<String> current = ConcurrentHashMap.newKeySet();
        private final Deque<String> errors = new ArrayDeque<>();
        private final AtomicLong filesDone = new AtomicLong();
        private final AtomicLong filesFailed = new AtomicLong();
        private final AtomicLong filesEmpty = new AtomicLong();
        private final AtomicLong filesDeleted = new AtomicLong();
        private final AtomicLong bytesDone = new AtomicLong();
        private final AtomicLong chunks = new AtomicLong();
        private final AtomicInteger consecutiveEmbedFailures = new AtomicInteger();
        private volatile long filesFound;
        private volatile long filesToProcess;
        private volatile long bytesTotal;
        private volatile long embedStartedAt;
        private volatile boolean cancelled;
        private volatile String fatal;
        private volatile IngestStatus.State state = IngestStatus.State.SCANNING;
        private volatile long lastCommit = System.currentTimeMillis();
        Thread thread;

        private ExecutorService embedPool;
        private ExecutorService parsePool;

        Job(AppSettings cfg, boolean retryFailed, boolean wipeFirst) {
            this.cfg = cfg;
            this.retryFailed = retryFailed;
            this.wipeFirst = wipeFirst;
        }

        void cancel() {
            cancelled = true;
            state = IngestStatus.State.CANCELLING;
        }

        IngestStatus snapshot() {
            return build(state, fatal, 0);
        }

        private IngestStatus build(IngestStatus.State s, String message, long finishedAt) {
            long end = finishedAt > 0 ? finishedAt : System.currentTimeMillis();
            double seconds = embedStartedAt > 0 ? Math.max(0.001, (end - embedStartedAt) / 1000.0) : 0;
            double rate = seconds > 0 ? chunks.get() / seconds : 0;
            long done = bytesDone.get();
            long eta = done > 0 && seconds > 1 && finishedAt == 0 ? (long) ((bytesTotal - done) / (done / seconds)) : -1;
            List<String> recent;
            synchronized (errors) {
                recent = List.copyOf(errors);
            }
            return new IngestStatus(s, message, startedAt, finishedAt, filesFound, filesToProcess, filesDone.get(),
                    filesFailed.get(), filesEmpty.get(), filesDeleted.get(), bytesTotal, done, chunks.get(), rate, eta,
                    List.copyOf(current), recent);
        }

        @Override
        public void run() {
            IngestStatus.State outcome = IngestStatus.State.DONE;
            try {
                execute();
                if (fatal != null) {
                    outcome = IngestStatus.State.FAILED;
                } else if (cancelled) {
                    outcome = IngestStatus.State.CANCELLED;
                }
            } catch (OllamaClient.UnavailableException | OllamaClient.RequestException | IOException | IllegalStateException e) {
                fatal = e.getMessage();
                outcome = IngestStatus.State.FAILED;
                log.warn("Ingest failed: {}", e.getMessage());
            } catch (RuntimeException e) {
                fatal = "Unexpected error: " + e;
                outcome = IngestStatus.State.FAILED;
                log.error("Ingest failed", e);
            } finally {
                shutdownPools();
                try {
                    index.commit();
                } catch (RuntimeException e) {
                    log.error("Final commit failed", e);
                    fatal = "Final commit failed: " + e.getMessage();
                    outcome = IngestStatus.State.FAILED;
                }
                synchronized (lifecycle) {
                    last = build(outcome, fatal, System.currentTimeMillis());
                    job = null;
                }
            }
        }

        private void execute() throws IOException {
            AppSettings.IndexSpec spec = cfg.index;
            int dims = probeEmbeddingModel(spec);
            if (dims > LuceneIndex.MAX_DIMENSIONS) {
                throw new IllegalStateException("Model " + spec.embeddingModel + " produces " + dims
                        + " dimensions, and the index supports at most " + LuceneIndex.MAX_DIMENSIONS + ".");
            }
            // Probe before wiping, so a typo in the model name can't destroy a working index.
            if (wipeFirst) {
                index.wipe();
            }
            index.activate(spec, dims);
            if (index.dimensions() != dims) {
                throw new IllegalStateException("The index holds " + index.dimensions() + "-dimension vectors but the model produces " + dims + ".");
            }

            Map<String, FileRecord> known = index.allFiles();
            List<Candidate> found = new ArrayList<>();
            Set<String> liveRoots = new HashSet<>();
            for (String source : cfg.sources) {
                Path root = Path.of(source);
                if (Files.isDirectory(root) && Files.isReadable(root)) {
                    liveRoots.add(source);
                    walk(root, source, found);
                } else {
                    addError(source + ": folder not found, skipping it and keeping its indexed files");
                }
                if (cancelled) {
                    return;
                }
            }
            filesFound = found.size();

            Set<String> seen = new HashSet<>();
            List<Candidate> todo = new ArrayList<>();
            for (Candidate c : found) {
                String id = fileId(c.path.toString());
                seen.add(id);
                FileRecord prior = known.get(id);
                boolean unchanged = prior != null && prior.size() == c.size && prior.mtime() == c.mtime;
                boolean retry = retryFailed && prior != null && prior.status() == FileRecord.Status.FAILED;
                if (!unchanged || retry) {
                    todo.add(c);
                }
            }
            removeStale(known, seen, liveRoots);
            filesToProcess = todo.size();
            bytesTotal = todo.stream().mapToLong(Candidate::size).sum();

            state = cancelled ? IngestStatus.State.CANCELLING : IngestStatus.State.RUNNING;
            embedStartedAt = System.currentTimeMillis();
            embedPool = Executors.newFixedThreadPool(cfg.ingest.embedConcurrency, daemon("embed"));
            parsePool = Executors.newCachedThreadPool(daemon("parse"));
            ExecutorService workers = Executors.newFixedThreadPool(cfg.ingest.fileWorkers, daemon("ingest-worker"));
            try {
                List<Future<?>> futures = new ArrayList<>(todo.size());
                for (Candidate c : todo) {
                    futures.add(workers.submit(() -> process(c, spec)));
                }
                for (Future<?> f : futures) {
                    try {
                        f.get();
                    } catch (ExecutionException e) {
                        log.error("Worker error", e.getCause());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        cancel();
                    }
                }
            } finally {
                workers.shutdownNow();
            }
        }

        private int probeEmbeddingModel(AppSettings.IndexSpec spec) {
            try {
                return ollama.embed(spec.embeddingModel, List.of(spec.documentPrefix + "probe"), spec.embedNumCtx).get(0).length;
            } catch (OllamaClient.RequestException e) {
                if (e.status == 404) {
                    throw new IllegalStateException("Embedding model \"" + spec.embeddingModel + "\" is not installed. Run: ollama pull " + spec.embeddingModel);
                }
                throw e;
            }
        }

        private void walk(Path root, String source, List<Candidate> out) throws IOException {
            List<PathMatcher> excludes = cfg.ingest.excludeGlobs.stream()
                    .map(g -> FileSystems.getDefault().getPathMatcher("glob:" + g))
                    .toList();
            Set<String> extensions = new HashSet<>(cfg.ingest.includeExtensions);
            long maxBytes = cfg.ingest.maxFileSizeMb * 1024L * 1024L;
            Set<FileVisitOption> options = cfg.ingest.followSymlinks ? EnumSet.of(FileVisitOption.FOLLOW_LINKS) : EnumSet.noneOf(FileVisitOption.class);

            Files.walkFileTree(root, options, Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (cancelled) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (!dir.equals(root) && (isHidden(dir) || matches(excludes, dir))) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile() || isHidden(file) || matches(excludes, file)
                            || !extensions.contains(extension(file))) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (attrs.size() > maxBytes) {
                        addError(file + ": skipped, larger than the " + cfg.ingest.maxFileSizeMb + " MB limit");
                        return FileVisitResult.CONTINUE;
                    }
                    out.add(new Candidate(file.toAbsolutePath().normalize(), source, attrs.size(), attrs.lastModifiedTime().toMillis()));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    addError(file + ": could not be read (" + e.getClass().getSimpleName() + ")");
                    return FileVisitResult.CONTINUE;
                }
            });
        }

        private boolean isHidden(Path p) {
            return cfg.ingest.skipHidden && p.getFileName() != null && p.getFileName().toString().startsWith(".");
        }

        private boolean matches(List<PathMatcher> matchers, Path p) {
            for (PathMatcher m : matchers) {
                if (m.matches(p)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Removes files that vanished or whose folder was removed from the sources. A configured folder that is
         * currently unavailable, such as an unplugged drive, is left alone so its embeddings aren't thrown away.
         */
        private void removeStale(Map<String, FileRecord> known, Set<String> seen, Set<String> liveRoots) {
            if (cancelled) {
                return;
            }
            for (FileRecord r : known.values()) {
                if (seen.contains(r.id())) {
                    continue;
                }
                boolean underUnavailableRoot = cfg.sources.stream()
                        .filter(s -> !liveRoots.contains(s))
                        .anyMatch(s -> Path.of(r.path()).startsWith(s));
                if (!underUnavailableRoot) {
                    index.deleteFile(r.id());
                    filesDeleted.incrementAndGet();
                }
            }
        }

        private void process(Candidate c, AppSettings.IndexSpec spec) {
            if (cancelled || fatal != null) {
                return;
            }
            String path = c.path.toString();
            String id = fileId(path);
            current.add(path);
            try {
                ParsedDocument parsed = parse(c);
                List<Chunk> pieces = Chunker.chunk(parsed.text(), spec);
                if (pieces.isEmpty()) {
                    index.writeFile(record(c, id, FileRecord.Status.EMPTY, null, parsed, 0), List.of());
                    filesEmpty.incrementAndGet();
                } else {
                    String filename = c.path.getFileName().toString();
                    List<float[]> vectors = embed(pieces, parsed, filename, spec);
                    if (cancelled || fatal != null) {
                        return;
                    }
                    FileRecord rec = record(c, id, FileRecord.Status.INDEXED, null, parsed, pieces.size());
                    List<Document> docs = new ArrayList<>(pieces.size());
                    for (Chunk p : pieces) {
                        docs.add(LuceneIndex.chunkDocument(rec, filename, parsed.title(), parsed.sectionAt(p.start()),
                                p.index(), parsed.pageAt(p.start()), parsed.pageAt(p.end() - 1), p.start(), p.end(), p.text(),
                                contentHash(p.text()), vectors.get(p.index())));
                    }
                    index.writeFile(rec, docs);
                    chunks.addAndGet(pieces.size());
                    consecutiveEmbedFailures.set(0);
                }
                if (parsed.truncated()) {
                    addError(path + ": truncated at the " + cfg.ingest.maxCharsPerFile + " character limit");
                }
                finish(c);
            } catch (CancellationException e) {
                // The file stays unrecorded, so the next scan picks it up again.
            } catch (OllamaClient.UnavailableException e) {
                failFatally(e.getMessage());
            } catch (OllamaClient.RequestException e) {
                if (e.status == 404) {
                    failFatally(e.getMessage());
                } else if (consecutiveEmbedFailures.incrementAndGet() >= MAX_CONSECUTIVE_EMBED_FAILURES) {
                    failFatally("Stopped after repeated embedding failures: " + e.getMessage());
                } else {
                    markFailed(c, id, "Embedding failed: " + e.getMessage());
                }
            } catch (DocumentParser.ParseFailure e) {
                markFailed(c, id, e.getMessage());
            } catch (RuntimeException | StackOverflowError | OutOfMemoryError e) {
                // A malformed document must not take down a multi-hour run.
                log.warn("Failed to index {}", path, e);
                markFailed(c, id, e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                current.remove(path);
                maybeCommit();
            }
        }

        private void failFatally(String message) {
            if (fatal == null) {
                fatal = message;
            }
        }

        private void finish(Candidate c) {
            filesDone.incrementAndGet();
            bytesDone.addAndGet(c.size);
        }

        private void markFailed(Candidate c, String id, String error) {
            addError(c.path + ": " + error);
            filesFailed.incrementAndGet();
            bytesDone.addAndGet(c.size);
            ParsedDocument none = new ParsedDocument("", null, new int[0], List.of(), false);
            index.writeFile(record(c, id, FileRecord.Status.FAILED, error, none, 0), List.of());
        }

        private FileRecord record(Candidate c, String id, FileRecord.Status status, String error, ParsedDocument parsed, int chunkCount) {
            return new FileRecord(id, c.path.toString(), extension(c.path), c.size, c.mtime, status, error, chunkCount,
                    parsed.text().length(), parsed.pageStarts().length, parsed.truncated(), System.currentTimeMillis());
        }

        private ParsedDocument parse(Candidate c) throws DocumentParser.ParseFailure {
            Future<ParsedDocument> task = parsePool.submit(() -> parser.parse(c.path, cfg.ingest.maxCharsPerFile));
            try {
                return task.get(cfg.ingest.parseTimeoutSeconds, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                task.cancel(true);
                throw new DocumentParser.ParseFailure("Parsing timed out after " + cfg.ingest.parseTimeoutSeconds + " seconds.", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                task.cancel(true);
                throw new CancellationException();
            } catch (ExecutionException e) {
                if (e.getCause() instanceof DocumentParser.ParseFailure pf) {
                    throw pf;
                }
                throw new DocumentParser.ParseFailure(e.getCause().toString(), e.getCause());
            }
        }

        private List<float[]> embed(List<Chunk> pieces, ParsedDocument parsed, String filename, AppSettings.IndexSpec spec) {
            int batchSize = cfg.ingest.embedBatchSize;
            List<Future<List<float[]>>> batches = new ArrayList<>();
            for (int i = 0; i < pieces.size(); i += batchSize) {
                List<String> inputs = new ArrayList<>();
                for (Chunk p : pieces.subList(i, Math.min(i + batchSize, pieces.size()))) {
                    inputs.add(embeddingText(p, parsed, filename, spec));
                }
                batches.add(embedPool.submit(() -> {
                    if (cancelled || fatal != null) {
                        throw new CancellationException();
                    }
                    return embedBatch(inputs, spec);
                }));
            }
            List<float[]> vectors = new ArrayList<>(pieces.size());
            try {
                for (Future<List<float[]>> b : batches) {
                    vectors.addAll(b.get());
                }
                return vectors;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException();
            } catch (ExecutionException e) {
                batches.forEach(b -> b.cancel(true));
                if (e.getCause() instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException(e.getCause());
            }
        }

        /** Splits a failing batch in half, so one bad chunk only fails its own file with a precise error. */
        private List<float[]> embedBatch(List<String> inputs, AppSettings.IndexSpec spec) {
            try {
                return ollama.embed(spec.embeddingModel, inputs, spec.embedNumCtx);
            } catch (OllamaClient.RequestException e) {
                if (inputs.size() == 1 || e.status == 404) {
                    throw e;
                }
                int mid = inputs.size() / 2;
                List<float[]> merged = new ArrayList<>(embedBatch(inputs.subList(0, mid), spec));
                merged.addAll(embedBatch(inputs.subList(mid, inputs.size()), spec));
                return merged;
            }
        }

        private String embeddingText(Chunk p, ParsedDocument parsed, String filename, AppSettings.IndexSpec spec) {
            StringBuilder sb = new StringBuilder(spec.documentPrefix);
            if (spec.embedTitle) {
                sb.append(parsed.title() != null ? parsed.title() : filename).append('\n');
                String section = parsed.sectionAt(p.start());
                if (section != null) {
                    sb.append(section).append('\n');
                }
            }
            return sb.append(p.text()).toString();
        }

        private void maybeCommit() {
            long now = System.currentTimeMillis();
            long due = lastCommit + cfg.ingest.commitIntervalSeconds * 1000L;
            if (now < due) {
                return;
            }
            synchronized (this) {
                if (lastCommit + cfg.ingest.commitIntervalSeconds * 1000L > now) {
                    return;
                }
                lastCommit = now;
            }
            index.commit();
        }

        private void addError(String error) {
            synchronized (errors) {
                errors.addFirst(error);
                while (errors.size() > MAX_RECENT_ERRORS) {
                    errors.removeLast();
                }
            }
        }

        private void shutdownPools() {
            if (embedPool != null) {
                embedPool.shutdownNow();
            }
            if (parsePool != null) {
                parsePool.shutdownNow();
            }
        }
    }

    public static String extension(Path p) {
        String name = p.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, name + "-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }
}
