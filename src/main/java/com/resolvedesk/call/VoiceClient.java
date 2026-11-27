package com.resolvedesk.call;

import com.resolvedesk.config.SettingsService;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Talks to the local voice service: speech to text, and text to speech. Audio passes through in memory and is never
 * stored. Only a loopback address is used, so call audio can't be sent off the machine by a settings change.
 */
@Component
public class VoiceClient {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern CODE = Pattern.compile("\\b([A-Z]{1,4})(\\d{4,})\\b");

    /**
     * @param logprob   Whisper's average log probability per token, about -0.2 when clear; null when nothing was said
     * @param noSpeech  how likely the audio was only noise, 0 to 1
     */
    public record Heard(String text, Double logprob, double noSpeech, long millis) {
        /** Too unsure to act on: the caller is asked to say it again. */
        public boolean unclear(double minConfidence) {
            return text.isBlank() || noSpeech > 0.6 || logprob != null && logprob < minConfidence;
        }
    }

    public record Voice(String id, String name, String accent, String gender) {}

    private final SettingsService settings;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private volatile long checkedAt;
    private volatile boolean up;

    public VoiceClient(SettingsService settings) {
        this.settings = settings;
    }

    /** Whether voice is on and the service answers; checked at most every 5 seconds. */
    public boolean available() {
        if (!settings.get().phone.voice) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - checkedAt > 5000) {
            try {
                up = http.send(HttpRequest.newBuilder(uri("/health")).timeout(Duration.ofSeconds(2)).GET().build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
            } catch (IOException | RuntimeException e) {
                up = false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                up = false;
            }
            checkedAt = now;
        }
        return up;
    }

    public Heard transcribe(byte[] audio, String contentType) {
        HttpRequest req = HttpRequest.newBuilder(uri("/stt")).timeout(Duration.ofSeconds(30))
                .header("Content-Type", contentType == null ? "application/octet-stream" : contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(audio)).build();
        JsonNode n = JSON.readTree(send(req, HttpResponse.BodyHandlers.ofString()));
        JsonNode lp = n.path("logprob");
        return new Heard(n.path("text").asString("").strip(), lp.isNumber() ? lp.asDouble() : null,
                n.path("noSpeech").asDouble(0), n.path("millis").asLong(0));
    }

    /** Speaks with the voice and speed from Settings. */
    public byte[] speak(String text) {
        var cfg = settings.get().phone;
        return speak(text, cfg.voiceName, cfg.voiceSpeed);
    }

    public byte[] speak(String text, String voice, double speed) {
        HttpRequest req = HttpRequest.newBuilder(uri("/tts")).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("text", speakable(text), "voice", voice, "speed", speed)))).build();
        return send(req, HttpResponse.BodyHandlers.ofByteArray());
    }

    /** The voices the service has installed. */
    public java.util.List<Voice> voices() {
        HttpRequest req = HttpRequest.newBuilder(uri("/voices")).timeout(Duration.ofSeconds(5)).GET().build();
        return JSON.readValue(send(req, HttpResponse.BodyHandlers.ofString()),
                new tools.jackson.core.type.TypeReference<java.util.List<Voice>>() {});
    }

    /**
     * A reply split into sentences, so the first can play while the rest are made. Very short sentences join the next
     * one, which sounds more natural than a pause after "Okay."
     */
    public static java.util.List<String> parts(String text) {
        java.util.List<String> out = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String s : text.strip().split("(?<=[.!?])\\s+(?=[\"A-Z0-9])")) {
            if (!current.isEmpty()) {
                current.append(' ');
            }
            current.append(s);
            if (current.length() >= 25) {
                out.add(current.toString());
                current.setLength(0);
            }
        }
        if (!current.isEmpty()) {
            if (out.isEmpty()) {
                out.add(current.toString());
            } else {
                out.set(out.size() - 1, out.get(out.size() - 1) + " " + current);
            }
        }
        return out;
    }

    /** Ticket numbers and IDs are read letter by letter and digit by digit, the way a person reads them out. */
    static String speakable(String text) {
        Matcher m = CODE.matcher(text);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            String letters = String.join(" ", m.group(1).split(""));
            String digits = String.join(" ", m.group(2).split(""));
            m.appendReplacement(b, Matcher.quoteReplacement(letters + ", " + digits));
        }
        m.appendTail(b);
        return b.toString();
    }

    private <T> T send(HttpRequest req, HttpResponse.BodyHandler<T> handler) {
        try {
            HttpResponse<T> res = http.send(req, handler);
            if (res.statusCode() != 200) {
                throw new IllegalArgumentException("The voice service couldn't process that (HTTP " + res.statusCode() + ").");
            }
            return res.body();
        } catch (IOException e) {
            up = false;
            throw new IllegalStateException("The voice service isn't running. Start it with voice/voice.sh start.", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
    }

    private URI uri(String path) {
        URI base = URI.create(settings.get().phone.voiceUrl.replaceAll("/+$", ""));
        String host = base.getHost();
        if (host == null || !(host.equals("127.0.0.1") || host.equals("localhost") || host.equals("::1") || host.equals("[::1]"))) {
            throw new IllegalStateException("The voice service must run on this machine (127.0.0.1).");
        }
        return URI.create(base + path);
    }
}
