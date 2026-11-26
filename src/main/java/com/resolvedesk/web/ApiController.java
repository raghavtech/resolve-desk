package com.resolvedesk.web;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.index.FileRecord;
import com.resolvedesk.index.LuceneIndex;
import com.resolvedesk.ingest.IngestService;
import com.resolvedesk.ingest.IngestStatus;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.rag.AskRequest;
import com.resolvedesk.rag.RagService;
import com.resolvedesk.rerank.RerankerModels;
import com.resolvedesk.search.SearchRequest;
import com.resolvedesk.search.SearchResult;
import com.resolvedesk.search.SearchService;
import jakarta.validation.Valid;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping("/api")
public class ApiController {
    private static final Set<String> PLAIN_TEXT = Set.of("txt", "md", "csv", "log");
    private static final Set<String> HTML = Set.of("html", "htm");

    private final SettingsService settings;
    private final LuceneIndex index;
    private final IngestService ingest;
    private final SearchService search;
    private final RagService rag;
    private final OllamaClient ollama;
    private final RerankerModels rerankerModels;
    private final ExecutorService askPool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "ask");
        t.setDaemon(true);
        return t;
    });

    public ApiController(SettingsService settings, LuceneIndex index, IngestService ingest, SearchService search,
                         RagService rag, OllamaClient ollama, RerankerModels rerankerModels) {
        this.settings = settings;
        this.index = index;
        this.ingest = ingest;
        this.search = search;
        this.rag = rag;
        this.ollama = ollama;
        this.rerankerModels = rerankerModels;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        AppSettings cfg = settings.get();
        Map<String, Object> ollamaStatus = new LinkedHashMap<>();
        List<String> models = List.of();
        try {
            ollamaStatus.put("version", ollama.version());
            models = ollama.listModels();
            ollamaStatus.put("reachable", true);
        } catch (RuntimeException e) {
            ollamaStatus.put("reachable", false);
            ollamaStatus.put("error", e.getMessage());
        }
        ollamaStatus.put("models", models);

        Map<String, Object> reranker = new LinkedHashMap<>();
        reranker.put("enabled", cfg.rerank.enabled);
        reranker.put("repo", cfg.rerank.huggingFaceRepo);
        reranker.put("installed", rerankerModels.installed(cfg.rerank));
        reranker.put("download", rerankerModels.download());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ollama", ollamaStatus);
        out.put("reranker", reranker);
        out.put("index", index.stats());
        out.put("activeSpec", index.activeSpec());
        out.put("dimensions", index.dimensions());
        out.put("reindexRequired", ingest.reindexRequired());
        out.put("ingest", ingest.status());
        out.put("dataDir", settings.dataDir().toString());
        return out;
    }

    @GetMapping("/settings")
    public AppSettings getSettings() {
        return settings.get();
    }

    @GetMapping("/settings/defaults")
    public AppSettings defaults() {
        return new AppSettings();
    }

    @PutMapping("/settings")
    public AppSettings putSettings(@Valid @RequestBody AppSettings next) {
        return settings.update(next);
    }

    @PostMapping("/sources/check")
    public Map<String, Object> checkSource(@RequestBody Map<String, String> body) {
        String path = SettingsService.normalizePath(body.getOrDefault("path", ""));
        Path p = path.isEmpty() ? null : Path.of(path);
        boolean ok = p != null && Files.isDirectory(p) && Files.isReadable(p);
        return Map.of("path", path, "ok", ok);
    }

    @PostMapping("/search")
    public SearchResult search(@Valid @RequestBody SearchRequest req) {
        return search.search(req);
    }

    @PostMapping(value = "/ask", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter ask(@Valid @RequestBody AskRequest req) {
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean cancelled = new AtomicBoolean();
        emitter.onCompletion(() -> cancelled.set(true));
        emitter.onError(e -> cancelled.set(true));
        emitter.onTimeout(() -> cancelled.set(true));
        askPool.submit(() -> {
            try {
                rag.ask(req, (name, data) -> send(emitter, name, data, cancelled), cancelled::get);
                emitter.complete();
            } catch (ClientGoneException e) {
                emitter.complete();
            } catch (RuntimeException e) {
                try {
                    send(emitter, "failure", Map.of("error", String.valueOf(e.getMessage())), cancelled);
                    emitter.complete();
                } catch (ClientGoneException gone) {
                    emitter.complete();
                }
            }
        });
        return emitter;
    }

    private static final class ClientGoneException extends RuntimeException {}

    private static void send(SseEmitter emitter, String name, Object data, AtomicBoolean cancelled) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            cancelled.set(true);
            throw new ClientGoneException();
        }
    }

    @PostMapping("/ingest/start")
    public IngestStatus startIngest(@RequestParam(defaultValue = "false") boolean retryFailed) {
        ingest.start(retryFailed);
        return ingest.status();
    }

    @PostMapping("/ingest/reindex")
    public IngestStatus reindex() {
        ingest.reindex();
        return ingest.status();
    }

    @PostMapping("/ingest/cancel")
    public IngestStatus cancelIngest() {
        ingest.cancel();
        return ingest.status();
    }

    @GetMapping("/files")
    public LuceneIndex.FilePage files(@RequestParam(required = false) String q,
                                      @RequestParam(required = false) FileRecord.Status status,
                                      @RequestParam(defaultValue = "0") int offset,
                                      @RequestParam(defaultValue = "50") int limit) {
        return index.listFiles(q, status, Math.max(0, offset), Math.max(1, Math.min(limit, 500)));
    }

    /** Serves only files the index knows about that are still inside a configured source folder. */
    @GetMapping("/files/{id}/raw")
    public ResponseEntity<Resource> raw(@PathVariable String id) throws IOException {
        FileRecord record = index.file(id);
        if (record == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "File not found in the index.");
        }
        Path path = Path.of(record.path());
        boolean insideSource = settings.get().sources.stream().anyMatch(s -> path.startsWith(Path.of(s)));
        if (!insideSource || !Files.isRegularFile(path)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "File is no longer available.");
        }
        String filename = path.getFileName().toString();
        ResponseEntity.BodyBuilder res = ResponseEntity.ok();
        if (record.ext().equals("pdf")) {
            res.contentType(MediaType.APPLICATION_PDF).header(HttpHeaders.CONTENT_DISPOSITION, disposition("inline", filename));
        } else if (PLAIN_TEXT.contains(record.ext())) {
            res.contentType(MediaType.parseMediaType("text/plain;charset=UTF-8"))
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition("inline", filename))
                    .header("Content-Security-Policy", "sandbox; default-src 'none'");
        } else if (HTML.contains(record.ext())) {
            // Indexed HTML is untrusted. The sandbox stops its scripts from running with access to this app's API.
            res.contentType(MediaType.TEXT_HTML)
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition("inline", filename))
                    .header("Content-Security-Policy", "sandbox; default-src 'none'; style-src 'unsafe-inline'; img-src data:");
        } else {
            res.contentType(MediaType.APPLICATION_OCTET_STREAM).header(HttpHeaders.CONTENT_DISPOSITION, disposition("attachment", filename));
        }
        return res.body(new FileSystemResource(path));
    }

    private static String disposition(String type, String filename) {
        return org.springframework.http.ContentDisposition.builder(type).filename(filename, java.nio.charset.StandardCharsets.UTF_8).build().toString();
    }

    @PostMapping("/reranker/download")
    public RerankerModels.Download downloadReranker() {
        rerankerModels.startDownload();
        return rerankerModels.download();
    }
}
