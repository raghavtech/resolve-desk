package com.resolvedesk.rerank;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;

/** Fetches reranker files from Hugging Face. This only runs when the user asks; the app never downloads on its own. */
@Component
public class RerankerModels {
    private static final Logger log = LoggerFactory.getLogger(RerankerModels.class);

    private final SettingsService settings;
    private volatile Download download = new Download(false, null, 0, 0, null);

    public RerankerModels(SettingsService settings) {
        this.settings = settings;
    }

    public record Download(boolean running, String repo, long bytesDone, long bytesTotal, String error) {}

    public Download download() {
        return download;
    }

    public Path modelDir(AppSettings.Rerank cfg) {
        return settings.dataDir().resolve("models").resolve(cfg.huggingFaceRepo.replace('/', '_'));
    }

    public Path onnxPath(AppSettings.Rerank cfg) {
        return modelDir(cfg).resolve(cfg.onnxFile.replace('/', '_'));
    }

    public Path tokenizerPath(AppSettings.Rerank cfg) {
        return modelDir(cfg).resolve("tokenizer.json");
    }

    public boolean installed(AppSettings.Rerank cfg) {
        return Files.isRegularFile(onnxPath(cfg)) && Files.isRegularFile(tokenizerPath(cfg));
    }

    public synchronized void startDownload() {
        if (download.running()) {
            return;
        }
        AppSettings.Rerank cfg = settings.get().rerank;
        download = new Download(true, cfg.huggingFaceRepo, 0, 0, null);
        Thread t = new Thread(() -> run(cfg), "reranker-download");
        t.setDaemon(true);
        t.start();
    }

    private void run(AppSettings.Rerank cfg) {
        try {
            Files.createDirectories(modelDir(cfg));
            fetch(cfg.huggingFaceRepo, "tokenizer.json", tokenizerPath(cfg));
            fetch(cfg.huggingFaceRepo, cfg.onnxFile, onnxPath(cfg));
            download = new Download(false, cfg.huggingFaceRepo, download.bytesDone(), download.bytesTotal(), null);
        } catch (IOException | RuntimeException e) {
            log.warn("Reranker download failed", e);
            download = new Download(false, cfg.huggingFaceRepo, 0, 0, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            download = new Download(false, cfg.huggingFaceRepo, 0, 0, "Interrupted");
        }
    }

    private void fetch(String repo, String file, Path target) throws IOException, InterruptedException {
        if (Files.isRegularFile(target)) {
            return;
        }
        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        URI uri = URI.create("https://huggingface.co/" + repo + "/resolve/main/" + file);
        HttpResponse<InputStream> res = http.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = res.body()) {
            if (res.statusCode() != 200) {
                throw new IOException("Hugging Face returned HTTP " + res.statusCode() + " for " + uri);
            }
            long total = res.headers().firstValueAsLong("content-length").orElse(0);
            Path part = target.resolveSibling(target.getFileName() + ".part");
            try (var out = Files.newOutputStream(part)) {
                byte[] buffer = new byte[1 << 16];
                long done = 0;
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                    done += n;
                    download = new Download(true, repo, done, total, null);
                }
            }
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
