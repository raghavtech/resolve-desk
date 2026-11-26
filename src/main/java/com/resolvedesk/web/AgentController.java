package com.resolvedesk.web;

import com.resolvedesk.agent.AgentRun;
import com.resolvedesk.agent.AgentRunStore;
import com.resolvedesk.agent.ResolverAgent;
import com.resolvedesk.auth.CurrentUser;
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

    public AgentController(ResolverAgent agent, AgentRunStore runs, com.resolvedesk.agent.AgentTraceStore traces) {
        this.agent = agent;
        this.runs = runs;
        this.traces = traces;
    }

    /**
     * The execution trace of every run on the ticket, newest first: model prompts and replies, searches with scored
     * results, policy checks and actions. Staff only, which the auth filter enforces for all of /api/agent.
     */
    @GetMapping("/{number}/trace")
    public List<com.resolvedesk.agent.AgentTrace> trace(@PathVariable String number) {
        return traces.traces(number);
    }

    @GetMapping("/{number}/runs")
    public List<AgentRun> history(@PathVariable String number) {
        return runs.runs(number);
    }

    /** Runs waiting for a person to approve an action, oldest first: the approval queue. */
    @GetMapping("/approvals")
    public List<AgentRun> approvals() {
        return runs.latestAll().stream().filter(r -> r.status == AgentRun.Status.AWAITING_APPROVAL)
                .sorted(Comparator.comparing(r -> r.startedAt)).toList();
    }

    @PostMapping("/{number}/approve")
    public AgentRun approve(@PathVariable String number) {
        return agent.approve(number, CurrentUser.get());
    }

    public record Reject(String reason) {}

    @PostMapping("/{number}/reject")
    public AgentRun reject(@PathVariable String number, @RequestBody Reject req) {
        return agent.reject(number, CurrentUser.get(), req.reason());
    }
}
