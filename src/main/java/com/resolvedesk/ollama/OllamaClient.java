package com.resolvedesk.ollama;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

@Component
public class OllamaClient {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_ATTEMPTS = 4;

    private final SettingsService settings;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public OllamaClient(SettingsService settings) {
        this.settings = settings;
    }

    /** Ollama could not be reached at all, as opposed to rejecting one particular request. */
    public static class UnavailableException extends RuntimeException {
        public UnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class RequestException extends RuntimeException {
        public final int status;

        public RequestException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    public record ChatStats(long promptTokens, long outputTokens, long evalMillis) {}

    public List<String> listModels() {
        HttpRequest req = request("/api/tags", Duration.ofSeconds(5)).GET().build();
        JsonNode body = JSON.readTree(send(req));
        List<String> names = new ArrayList<>();
        body.path("models").forEach(m -> names.add(m.path("name").asString()));
        return names;
    }

    public String version() {
        HttpRequest req = request("/api/version", Duration.ofSeconds(3)).GET().build();
        return JSON.readTree(send(req)).path("version").asString();
    }

    public List<float[]> embed(String model, List<String> inputs, int numCtx) {
        AppSettings.Ollama cfg = settings.get().ollama;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("input", inputs);
        payload.put("truncate", true);
        payload.put("keep_alive", cfg.keepAlive);
        payload.put("options", Map.of("num_ctx", numCtx));
        String body = JSON.writeValueAsString(payload);

        HttpRequest req = request("/api/embed", Duration.ofSeconds(cfg.requestTimeoutSeconds))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        JsonNode embeddings = JSON.readTree(sendWithRetry(req)).path("embeddings");
        if (embeddings.size() != inputs.size()) {
            throw new RequestException(500, "Ollama returned " + embeddings.size() + " embeddings for " + inputs.size() + " inputs.");
        }
        List<float[]> vectors = new ArrayList<>(inputs.size());
        for (JsonNode e : embeddings) {
            float[] v = new float[e.size()];
            boolean nonZero = false;
            for (int i = 0; i < v.length; i++) {
                v[i] = e.get(i).floatValue();
                if (!Float.isFinite(v[i])) {
                    throw new RequestException(500, "Model " + model + " returned a non-finite embedding.");
                }
                nonZero |= v[i] != 0;
            }
            if (!nonZero) {
                throw new RequestException(500, "Model " + model + " returned an all-zero embedding.");
            }
            vectors.add(v);
        }
        return vectors;
    }

    public ChatStats chatStream(String system, String user, Consumer<String> onToken, BooleanSupplier cancelled) {
        AppSettings s = settings.get();
        AppSettings.Generation g = s.generation;
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("temperature", g.temperature);
        options.put("top_p", g.topP);
        options.put("top_k", g.topK);
        options.put("repeat_penalty", g.repeatPenalty);
        options.put("num_ctx", g.numCtx);
        options.put("num_predict", g.numPredict);
        if (g.seed >= 0) {
            options.put("seed", g.seed);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", g.model);
        payload.put("stream", true);
        payload.put("keep_alive", s.ollama.keepAlive);
        payload.put("options", options);
        payload.put("messages", List.of(
                Map.of("role", "system", "content", system),
                Map.of("role", "user", "content", user)));

        HttpRequest req = request("/api/chat", Duration.ofSeconds(s.ollama.requestTimeoutSeconds))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)))
                .build();
        try {
            HttpResponse<InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            // Closing the stream drops the connection, which is what makes Ollama stop generating.
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
                if (res.statusCode() != 200) {
                    StringBuilder err = new StringBuilder();
                    reader.lines().forEach(err::append);
                    throw new RequestException(res.statusCode(), errorMessage(err.toString(), res.statusCode()));
                }
                String line;
                while ((line = reader.readLine()) != null) {
                    if (cancelled.getAsBoolean()) {
                        return null;
                    }
                    if (line.isBlank()) {
                        continue;
                    }
                    JsonNode node = JSON.readTree(line);
                    if (node.hasNonNull("error")) {
                        throw new RequestException(500, node.get("error").asString());
                    }
                    String token = node.path("message").path("content").asString("");
                    if (!token.isEmpty()) {
                        onToken.accept(token);
                    }
                    if (node.path("done").asBoolean()) {
                        return new ChatStats(node.path("prompt_eval_count").asLong(),
                                node.path("eval_count").asLong(),
                                node.path("eval_duration").asLong() / 1_000_000);
                    }
                }
            }
            return null;
        } catch (IOException e) {
            throw unavailable(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UnavailableException("Interrupted while calling Ollama.", e);
        }
    }

    /** One non-streamed reply constrained to JSON, at temperature 0 so the same ticket rewrites the same way. */
    public String chatJson(String model, String system, String user) {
        return chatJson(model, system, user, 400);
    }

    private static final ThreadLocal<LlmCallListener> OBSERVER = new ThreadLocal<>();

    /**
     * Reports every JSON chat call on this thread to the listener until the returned scope closes. The AI specialist
     * uses it to trace the exact prompts and replies of each step, including calls made deep inside the search.
     */
    /** Ends an {@link #observe} registration. Closing can't fail, so try-with-resources needs no catch. */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    public static Scope observe(LlmCallListener listener) {
        LlmCallListener previous = OBSERVER.get();
        OBSERVER.set(listener);
        return () -> {
            if (previous == null) {
                OBSERVER.remove();
            } else {
                OBSERVER.set(previous);
            }
        };
    }

    /** As above, with room for a longer reply such as a whole knowledge article. */
    public final String chatJson(String model, String system, String user, int maxTokens) {
        LlmCallListener listener = OBSERVER.get();
        long started = System.currentTimeMillis();
        try {
            String reply = doChatJson(model, system, user, maxTokens);
            if (listener != null) {
                listener.call(model, system, user, maxTokens, reply, System.currentTimeMillis() - started, null);
            }
            return reply;
        } catch (RuntimeException e) {
            if (listener != null) {
                listener.call(model, system, user, maxTokens, null, System.currentTimeMillis() - started, String.valueOf(e.getMessage()));
            }
            throw e;
        }
    }

    /** The call itself. Tests override this, so tracing still sees their replies. */
    protected String doChatJson(String model, String system, String user, int maxTokens) {
        AppSettings s = settings.get();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", model);
        payload.put("stream", false);
        payload.put("format", "json");
        payload.put("keep_alive", s.ollama.keepAlive);
        payload.put("options", Map.of("temperature", 0, "num_ctx", 8192, "num_predict", maxTokens));
        payload.put("messages", List.of(
                Map.of("role", "system", "content", system),
                Map.of("role", "user", "content", user)));
        HttpRequest req = request("/api/chat", Duration.ofSeconds(s.ollama.requestTimeoutSeconds))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(payload)))
                .build();
        return JSON.readTree(send(req)).path("message").path("content").asString("");
    }

    private String sendWithRetry(HttpRequest req) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(500L << attempt);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new UnavailableException("Interrupted while retrying Ollama.", e);
                }
            }
            try {
                return send(req);
            } catch (RequestException e) {
                if (e.status < 500) {
                    throw e;
                }
                last = e;
            } catch (UnavailableException e) {
                last = e;
            }
        }
        throw last;
    }

    private String send(HttpRequest req) {
        try {
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                throw new RequestException(res.statusCode(), errorMessage(res.body(), res.statusCode()));
            }
            return res.body();
        } catch (IOException e) {
            throw unavailable(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UnavailableException("Interrupted while calling Ollama.", e);
        }
    }

    private UnavailableException unavailable(IOException e) {
        String url = settings.get().ollama.baseUrl;
        String message = e instanceof ConnectException
                ? "Cannot reach Ollama at " + url + ". Is it running?"
                : e instanceof HttpTimeoutException
                ? "Ollama at " + url + " timed out. Raise the request timeout if the model is slow to load."
                : "Lost the connection to Ollama at " + url + ": " + e.getMessage();
        return new UnavailableException(message, e);
    }

    private static String errorMessage(String body, int status) {
        try {
            String error = JSON.readTree(body).path("error").asString("");
            if (!error.isEmpty()) {
                return error;
            }
        } catch (RuntimeException ignored) {
            // Not JSON: fall through to the raw body.
        }
        return "Ollama returned HTTP " + status + (body == null || body.isBlank() ? "" : ": " + body);
    }

    private HttpRequest.Builder request(String path, Duration timeout) {
        return HttpRequest.newBuilder(URI.create(settings.get().ollama.baseUrl + path)).timeout(timeout);
    }
}
