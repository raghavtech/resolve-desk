package com.resolvedesk.web;

import com.resolvedesk.auth.CurrentUser;
import com.resolvedesk.incident.ChangeEvent;
import com.resolvedesk.incident.ChangeService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Change events. Support staff can read them and see which articles need review; only the IT admin can edit them,
 * because they change how every ticket's search ranks.
 */
@RestController
@RequestMapping("/api/changes")
public class ChangeController {
    private final ChangeService changes;

    public ChangeController(ChangeService changes) {
        this.changes = changes;
    }

    @GetMapping
    public List<ChangeService.Listed> list() {
        return changes.listWithImpact();
    }

    @GetMapping("/stale-articles")
    public List<ChangeService.StaleArticle> staleArticles() {
        return changes.staleArticles();
    }

    @PostMapping
    public ChangeEvent create(@RequestBody ChangeService.Input in) {
        return changes.create(in, CurrentUser.get().name());
    }

    @PutMapping("/{id}")
    public ChangeEvent update(@PathVariable String id, @RequestBody ChangeService.Input in) {
        return changes.update(id, in);
    }

    @DeleteMapping("/{id}")
    public Map<String, Boolean> delete(@PathVariable String id) {
        changes.delete(id);
        return Map.of("deleted", true);
    }

    @DeleteMapping
    public Map<String, Boolean> wipe() {
        changes.wipe();
        return Map.of("deleted", true);
    }

    @PostMapping("/sample")
    public ChangeService.ImportReport sample() {
        return changes.importSample();
    }
}
