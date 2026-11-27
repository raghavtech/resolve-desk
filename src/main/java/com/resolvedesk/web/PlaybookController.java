package com.resolvedesk.web;

import com.resolvedesk.auth.CurrentUser;
import com.resolvedesk.experience.ExperienceService;
import com.resolvedesk.experience.Playbook;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * What the AI specialist has learned: lessons, playbooks and how often shadow recognition was right. Staff read it
 * and approve or retire playbooks; only an admin forgets everything.
 */
@RestController
@RequestMapping("/api/playbooks")
public class PlaybookController {
    private final ExperienceService experience;

    public PlaybookController(ExperienceService experience) {
        this.experience = experience;
    }

    @GetMapping
    public ExperienceService.Overview overview() {
        return experience.overview();
    }

    @GetMapping("/{id}")
    public ExperienceService.Detail detail(@PathVariable String id) {
        return experience.detail(id);
    }

    /** Starts a consolidation in the background; poll the overview for when it ends. */
    @PostMapping("/consolidate")
    public Map<String, Boolean> consolidate() {
        return Map.of("started", experience.consolidateAsync());
    }

    /** Learns from tickets resolved before experience was recorded, then consolidates. */
    @PostMapping("/learn-history")
    public Map<String, Object> learnFromHistory() {
        int added = experience.learnFromHistory();
        return Map.of("added", added, "started", experience.consolidateAsync());
    }

    @PostMapping("/{id}/approve")
    public Playbook approve(@PathVariable String id) {
        return experience.approve(id, CurrentUser.get().name());
    }

    @DeleteMapping("/{id}/approve")
    public Playbook revoke(@PathVariable String id) {
        return experience.revokeApproval(id);
    }

    /** A person's version of the title, summary, steps and actions. Consolidation won't rewrite them after this. */
    @PutMapping("/{id}")
    public Playbook edit(@PathVariable String id, @RequestBody ExperienceService.Edit edit) {
        return experience.edit(id, edit, CurrentUser.get().name());
    }

    /** Back to the steps and actions learned from the fixes. */
    @DeleteMapping("/{id}/edit")
    public Playbook resetEdit(@PathVariable String id) {
        return experience.resetEdit(id);
    }

    @PostMapping("/{id}/retire")
    public Playbook retire(@PathVariable String id) {
        return experience.retire(id, CurrentUser.get().name());
    }

    @PostMapping("/{id}/reinstate")
    public Playbook reinstate(@PathVariable String id) {
        return experience.reinstate(id);
    }

    @DeleteMapping
    public Map<String, Boolean> reset() {
        experience.reset();
        return Map.of("reset", true);
    }
}
