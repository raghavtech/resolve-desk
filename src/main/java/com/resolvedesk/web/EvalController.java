package com.resolvedesk.web;

import com.resolvedesk.eval.EvalReport;
import com.resolvedesk.eval.EvalRequest;
import com.resolvedesk.eval.EvaluationService;
import com.resolvedesk.eval.GoldenSet;
import com.resolvedesk.eval.ReportFormatter;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The evaluation harness. A run takes minutes, so POST starts it and GET reports progress and the latest report.
 * Admin only, like the other settings tools.
 */
@RestController
@RequestMapping("/api/eval")
public class EvalController {
    private final EvaluationService eval;

    public EvalController(EvaluationService eval) {
        this.eval = eval;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public EvaluationService.Status start(@Valid @RequestBody(required = false) EvalRequest request) {
        try {
            return eval.start(request == null ? EvalRequest.defaults() : request);
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /** Progress of the current or last run, and the latest report's summary. */
    @GetMapping
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", eval.status());
        EvalReport r = eval.latest();
        if (r != null) {
            out.put("latest", Map.of("id", r.id(), "startedAt", r.startedAt(), "setup", r.setup(),
                    "baseline", r.baseline(), "ablations", r.ablations(), "warnings", r.warnings()));
        }
        out.put("reports", eval.reports());
        return out;
    }

    @DeleteMapping
    public EvaluationService.Status cancel() {
        eval.cancel();
        return eval.status();
    }

    @GetMapping("/golden-set")
    public GoldenSet goldenSet() {
        return GoldenSet.load();
    }

    @GetMapping("/reports")
    public List<String> reports() {
        return eval.reports();
    }

    @GetMapping("/reports/{id}")
    public EvalReport report(@PathVariable String id) {
        return find(id);
    }

    @GetMapping(value = "/reports/{id}.md", produces = MediaType.TEXT_PLAIN_VALUE)
    public String markdown(@PathVariable String id) {
        return ReportFormatter.markdown(find(id));
    }

    private EvalReport find(String id) {
        EvalReport r = "latest".equals(id) ? eval.latest() : eval.report(id);
        if (r == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No evaluation report " + id + ".");
        }
        return r;
    }
}
