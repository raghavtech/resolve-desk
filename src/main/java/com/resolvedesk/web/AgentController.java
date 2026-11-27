package com.resolvedesk.web;

import com.resolvedesk.agent.AgentRun;
import com.resolvedesk.agent.AgentRunStore;
import com.resolvedesk.agent.ResolverAgent;
import com.resolvedesk.auth.CurrentUser;
import com.resolvedesk.incident.IncidentIndex;
import com.resolvedesk.incident.Viewer;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.List;

/** Support staff: the AI specialist's runs, and approving or rejecting the actions it waits on. */
@RestController
@RequestMapping("/api/agent")
public class AgentController {
    private final ResolverAgent agent;
    private final AgentRunStore runs;
    private final com.resolvedesk.agent.AgentTraceStore traces;
    private final IncidentIndex index;

    public AgentController(ResolverAgent agent, AgentRunStore runs, com.resolvedesk.agent.AgentTraceStore traces,
                           IncidentIndex index) {
        this.agent = agent;
        this.runs = runs;
        this.traces = traces;
        this.index = index;
    }

    /** Restricted cases outside the person's groups don't exist as far as they can tell. */
    private String check(String number) {
        if (!Viewer.of(CurrentUser.get()).canSee(index.get(number))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ticket " + number + " doesn't exist.");
        }
        return number;
    }

    /**
     * The execution trace of every run on the ticket, newest first: model prompts and replies, searches with scored
     * results, policy checks and actions. Staff only, which the auth filter enforces for all of /api/agent.
     */
    @GetMapping("/{number}/trace")
    public List<com.resolvedesk.agent.AgentTrace> trace(@PathVariable String number) {
        return traces.traces(check(number));
    }

    @GetMapping("/{number}/runs")
    public List<AgentRun> history(@PathVariable String number) {
        return runs.runs(check(number));
    }

    /** Runs waiting for a person to approve an action, oldest first: the approval queue. */
    @GetMapping("/approvals")
    public List<AgentRun> approvals() {
        Viewer me = Viewer.of(CurrentUser.get());
        return runs.latestAll().stream().filter(r -> r.status == AgentRun.Status.AWAITING_APPROVAL)
                .filter(r -> me.canSee(index.get(r.ticket)))
                .sorted(Comparator.comparing(r -> r.startedAt)).toList();
    }

    @PostMapping("/{number}/approve")
    public AgentRun approve(@PathVariable String number) {
        return agent.approve(check(number), CurrentUser.get());
    }

    public record Reject(String reason) {}

    @PostMapping("/{number}/reject")
    public AgentRun reject(@PathVariable String number, @RequestBody Reject req) {
        return agent.reject(check(number), CurrentUser.get(), req.reason());
    }
}
