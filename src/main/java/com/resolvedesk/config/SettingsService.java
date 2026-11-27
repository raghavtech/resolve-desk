package com.resolvedesk.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

@Service
public class SettingsService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern REPO = Pattern.compile("[\\w.-]+/[\\w.-]+");

    private final Path dataDir;
    private final Path file;
    private volatile AppSettings current;

    public SettingsService(@Value("${resolvedesk.data-dir}") String dataDir) throws IOException {
        this.dataDir = Path.of(dataDir).toAbsolutePath();
        Files.createDirectories(this.dataDir);
        this.file = this.dataDir.resolve("settings.json");
        this.current = Files.exists(file) ? JSON.readValue(file.toFile(), AppSettings.class) : new AppSettings();
    }

    public Path dataDir() {
        return dataDir;
    }

    public AppSettings get() {
        return current;
    }

    public synchronized AppSettings update(AppSettings next) {
        validate(next);
        normalize(next);
        Path tmp = file.resolveSibling("settings.json.tmp");
        try {
            Files.writeString(tmp, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(next));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save settings to " + file, e);
        }
        current = next;
        return next;
    }

    public static String specJson(AppSettings.IndexSpec spec) {
        return JSON.writeValueAsString(spec);
    }

    public static AppSettings.IndexSpec parseSpec(String json) {
        return JSON.readValue(json, AppSettings.IndexSpec.class);
    }

    private static void validate(AppSettings s) {
        // The disclosure that it's an AI, transcribed, and that a person is one ask away can't be scripted out.
        for (String g : java.util.List.of(s.phone.script.greeting, s.phone.script.greetingPhone)) {
            if (!g.isBlank() && !g.contains("{disclosure}")) {
                throw new IllegalArgumentException("A greeting must include {disclosure}, which tells callers they're talking "
                        + "to an AI, that the call is transcribed, and that they can ask for a person.");
            }
        }
        for (AppSettings.Redirect r : s.phone.redirects) {
            if (r.keywords.isBlank() || r.reply.isBlank()) {
                throw new IllegalArgumentException("Each redirected topic needs keywords and a reply.");
            }
        }
        if (s.phone.transferPhrases.size() > 50 || s.phone.redirects.size() > 50) {
            throw new IllegalArgumentException("Up to 50 transfer phrases and 50 redirected topics.");
        }
        if (s.index.chunkOverlap >= s.index.chunkSize) {
            throw new IllegalArgumentException("Chunk overlap must be smaller than chunk size.");
        }
        if (s.index.minChunkSize >= s.index.chunkSize) {
            throw new IllegalArgumentException("Minimum chunk size must be smaller than chunk size.");
        }
        if (!REPO.matcher(s.rerank.huggingFaceRepo).matches()) {
            throw new IllegalArgumentException("Reranker repository must look like owner/name.");
        }
        if (s.rerank.onnxFile.contains("..") || s.rerank.onnxFile.startsWith("/")) {
            throw new IllegalArgumentException("Reranker ONNX file must be a path inside the repository.");
        }
        if (!s.generation.userTemplate.contains("{context}") || !s.generation.userTemplate.contains("{question}")) {
            throw new IllegalArgumentException("The prompt template must contain {context} and {question}.");
        }
        if (!s.incidents.userTemplate.contains("{incidents}") || !s.incidents.userTemplate.contains("{ticket}")) {
            throw new IllegalArgumentException("The incident prompt template must contain {incidents} and {ticket}.");
        }
        if (s.agent.approvalMinScore > s.agent.autoMinScore) {
            throw new IllegalArgumentException("The approval score can't be higher than the automatic action score.");
        }
        if (s.playbooks.assistedMinSuccesses > s.playbooks.reflexMinSuccesses) {
            throw new IllegalArgumentException("Reflex can't need fewer successes than Assisted.");
        }
        if (!s.privacy.employeeIdPattern.isBlank()) {
            com.resolvedesk.privacy.PiiRedactor.check("Employee ID format", s.privacy.employeeIdPattern);
        }
        java.util.Set<String> ruleNames = new java.util.HashSet<>();
        for (AppSettings.PiiRule r : s.privacy.customRules) {
            com.resolvedesk.privacy.PiiRedactor.check(r.name, r.pattern);
            if (!ruleNames.add(r.name.trim().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Two privacy rules are both called \"" + r.name.trim() + "\".");
            }
        }
        for (AppSettings.AccessRule r : s.access.rules) {
            if (r.phrases.stream().allMatch(String::isBlank)) {
                throw new IllegalArgumentException("The access rule \"" + r.name.trim() + "\" needs at least one phrase.");
            }
            if (r.groups.stream().allMatch(String::isBlank)) {
                throw new IllegalArgumentException("The access rule \"" + r.name.trim() + "\" needs at least one group to share with.");
            }
        }
        if (s.retrieval.vectorNumCandidates < s.retrieval.vectorTopK) {
            throw new IllegalArgumentException("Vector search candidates must be at least the vector top K.");
        }
    }

    private static void normalize(AppSettings s) {
        s.sources = s.sources.stream().map(SettingsService::normalizePath).filter(p -> !p.isEmpty()).distinct().toList();
        s.ingest.includeExtensions = cleanExtensions(s.ingest.includeExtensions);
        s.ollama.baseUrl = s.ollama.baseUrl.replaceAll("/+$", "");
    }

    private static List<String> cleanExtensions(List<String> extensions) {
        return extensions.stream()
                .map(e -> e.trim().toLowerCase(Locale.ROOT).replaceFirst("^\\.", ""))
                .filter(e -> !e.isEmpty())
                .distinct()
                .toList();
    }

    public static String normalizePath(String raw) {
        String p = raw.trim().replaceAll("^['\"]|['\"]$", "");
        if (p.isEmpty()) {
            return "";
        }
        if (p.equals("~") || p.startsWith("~/")) {
            p = System.getProperty("user.home") + p.substring(1);
        }
        return Path.of(p).toAbsolutePath().normalize().toString();
    }
}
