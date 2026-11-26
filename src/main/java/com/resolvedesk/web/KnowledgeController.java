package com.resolvedesk.web;

import com.resolvedesk.incident.Article;
import com.resolvedesk.incident.KnowledgeIndex;
import com.resolvedesk.incident.KnowledgeService;
import com.resolvedesk.incident.Ticket;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

/** Knowledge articles. Search uses only published, active, unexpired ones, so drafts are safe to keep here. */
@RestController
@RequestMapping("/api/kb")
public class KnowledgeController {
    private final KnowledgeIndex index;
    private final KnowledgeService knowledge;

    public KnowledgeController(KnowledgeIndex index, KnowledgeService knowledge) {
        this.index = index;
        this.knowledge = knowledge;
    }

    @GetMapping
    public KnowledgeIndex.Page list(@RequestParam(required = false) String category,
                                    @RequestParam(required = false) String state,
                                    @RequestParam(defaultValue = "0") int offset,
                                    @RequestParam(defaultValue = "50") int limit) {
        return index.list(category == null || category.isBlank() ? null : Ticket.Category.parse(category),
                state == null || state.isBlank() ? null : Article.State.parse(state),
                Math.max(0, offset), Math.max(1, Math.min(limit, 500)));
    }

    @GetMapping("/stats")
    public KnowledgeIndex.Stats stats() {
        return index.stats(Instant.now());
    }

    @GetMapping("/{number}")
    public Article get(@PathVariable String number) {
        Article a = index.get(number);
        if (a == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Knowledge article " + number + " doesn't exist.");
        }
        return a;
    }

    @PostMapping
    public Article create(@Valid @RequestBody KnowledgeService.ArticleInput in) {
        return knowledge.create(in);
    }

    @PutMapping("/{number}")
    public Article update(@PathVariable String number, @Valid @RequestBody KnowledgeService.ArticleInput in) {
        return knowledge.update(number, in);
    }

    @PostMapping("/{number}/state")
    public Article setState(@PathVariable String number, @RequestBody Map<String, String> body) {
        return knowledge.setState(number, Article.State.parse(body.get("state")));
    }

    /** Drafts an article for an issue the knowledge base doesn't cover yet, saved in the Draft state. */
    @PostMapping("/draft")
    public KnowledgeService.DraftResult draft(@Valid @RequestBody KnowledgeService.DraftRequest req) {
        return knowledge.draft(req);
    }

    @PostMapping("/import")
    public KnowledgeService.ImportReport importFile(@RequestParam("file") MultipartFile file,
                                                    @RequestParam(defaultValue = "false") boolean replace) throws IOException {
        return knowledge.importFile(file.getOriginalFilename(), new String(file.getBytes(), StandardCharsets.UTF_8), replace);
    }

    @PostMapping("/import/sample")
    public KnowledgeService.ImportReport importSample() {
        return knowledge.importSample();
    }

    @DeleteMapping
    public Map<String, Boolean> deleteAll() {
        index.wipe();
        return Map.of("deleted", true);
    }
}
