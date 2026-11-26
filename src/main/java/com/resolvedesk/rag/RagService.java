package com.resolvedesk.rag;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.index.LuceneIndex;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.search.SearchRequest;
import com.resolvedesk.search.SearchResult;
import com.resolvedesk.search.SearchService;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

@Service
public class RagService {
    private final SettingsService settings;
    private final SearchService search;
    private final OllamaClient ollama;
    private final LuceneIndex index;

    public RagService(SettingsService settings, SearchService search, OllamaClient ollama, LuceneIndex index) {
        this.settings = settings;
        this.search = search;
        this.ollama = ollama;
        this.index = index;
    }

    /** Emits "sources", then "token" events, then "done". */
    public void ask(AskRequest req, BiConsumer<String, Object> emit, BooleanSupplier cancelled) {
        AppSettings cfg = settings.get();
        AppSettings.Retrieval r = cfg.retrieval;
        SearchResult result = search.search(new SearchRequest(req.question(), req.mode(), req.rerank(),
                Math.max(r.topK, r.contextChunks), req.extensions(), req.pathPrefix()));
        emit.accept("sources", result);

        if (result.hits().isEmpty()) {
            emit.accept("token", Map.of("t", "I couldn't find anything relevant to that in the indexed documents."));
            emit.accept("done", Map.of("passages", 0));
            return;
        }

        PromptBuilder.Context context = PromptBuilder.buildContext(result.hits(), r.contextChunks, r.contextNeighbors, r.maxContextChars, r.contextMinRerankScore,
                hit -> index.chunksInRange(hit.fileId(), Math.max(0, hit.chunkIndex() - r.contextNeighbors), hit.chunkIndex() + r.contextNeighbors));
        String prompt = PromptBuilder.fill(cfg.generation.userTemplate, context.text(), req.question());

        long started = System.currentTimeMillis();
        OllamaClient.ChatStats stats = ollama.chatStream(cfg.generation.systemPrompt, prompt,
                token -> emit.accept("token", Map.of("t", token)), cancelled);

        Map<String, Object> done = new LinkedHashMap<>();
        done.put("model", cfg.generation.model);
        done.put("passages", context.ranks().size());
        done.put("usedRanks", context.ranks());
        done.put("contextChars", context.text().length());
        done.put("contextTrimmed", context.trimmed());
        done.put("totalMillis", System.currentTimeMillis() - started);
        if (stats != null) {
            done.put("promptTokens", stats.promptTokens());
            done.put("outputTokens", stats.outputTokens());
            done.put("evalMillis", stats.evalMillis());
            // Ollama drops prompt text silently once it exceeds num_ctx, so make that visible.
            done.put("contextFull", stats.promptTokens() >= cfg.generation.numCtx);
        }
        if (!cancelled.getAsBoolean()) {
            emit.accept("done", done);
        }
    }
}
