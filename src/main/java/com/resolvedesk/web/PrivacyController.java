package com.resolvedesk.web;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.privacy.PiiRedactor;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PII masking: which detectors run, the admin's own rules, the allow-list, and a test bench that shows what a
 * configuration would mask before it's saved. Admin only.
 */
@RestController
@RequestMapping("/api/privacy")
public class PrivacyController {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final SettingsService settings;
    private final PiiRedactor redactor;
    private final com.resolvedesk.incident.TicketService tickets;

    public PrivacyController(SettingsService settings, PiiRedactor redactor, com.resolvedesk.incident.TicketService tickets) {
        this.settings = settings;
        this.redactor = redactor;
        this.tickets = tickets;
    }

    /** Which tickets are restricted, and to whom. */
    @GetMapping("/access")
    public AppSettings.Access access() {
        return settings.get().access;
    }

    /** Saves the rules. New and changed tickets follow them at once; run apply for the ones already there. */
    @PutMapping("/access")
    public AppSettings.Access saveAccess(@Valid @RequestBody AppSettings.Access access) {
        AppSettings next = JSON.readValue(JSON.writeValueAsString(settings.get()), AppSettings.class);
        next.access = access;
        return settings.update(next).access;
    }

    /** Runs the rules over existing tickets, except those a person set by hand. */
    @PostMapping("/access/apply")
    public Map<String, Integer> applyAccess() {
        return Map.of("restricted", tickets.reapplyAccess());
    }

    @GetMapping
    public Map<String, Object> get() {
        return Map.of("config", settings.get().privacy, "builtIns", PiiRedactor.BUILT_INS);
    }

    @PutMapping
    public AppSettings.Privacy save(@Valid @RequestBody AppSettings.Privacy privacy) {
        AppSettings next = JSON.readValue(JSON.writeValueAsString(settings.get()), AppSettings.class);
        next.privacy = privacy;
        return settings.update(next).privacy;
    }

    /** @param config the configuration to try; null uses the saved one */
    public record TestRequest(String text, AppSettings.Privacy config) {}

    public record TestResult(String redacted, List<PiiRedactor.Finding> findings) {}

    @PostMapping("/test")
    public TestResult test(@RequestBody TestRequest req) {
        AppSettings.Privacy cfg = req.config() == null ? settings.get().privacy : req.config();
        cfg.customRules.forEach(r -> PiiRedactor.check(r.name, r.pattern));
        String text = req.text() == null ? "" : req.text();
        if (text.length() > 20_000) {
            throw new IllegalArgumentException("Test text is limited to 20,000 characters.");
        }
        // A copy, switched on: the test bench shows what each rule would do even while masking is off, and saved
        // settings are never mutated in place.
        AppSettings.Privacy trial = JSON.readValue(JSON.writeValueAsString(cfg), AppSettings.Privacy.class);
        trial.enabled = true;
        return new TestResult(redactor.redact(text, trial, Set.of()).text(), redactor.find(text, trial, Set.of()));
    }
}
