package com.resolvedesk.agent;

import com.resolvedesk.incident.TriageService;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** One pass of the AI specialist over a ticket: the timeline, plan, critique, actions and outcome. */
public class AgentRun {
    public enum Status {
        RUNNING,
        /** An action waits for a support person to approve it. */
        AWAITING_APPROVAL,
        /** Steps or a question went to the requester, who confirms or replies. */
        AWAITING_REQUESTER,
        RESOLVED,
        HANDED_OFF,
        FAILED,
        /** Replaced by a newer run, for example after the requester answered a question. */
        CONTINUED,
        /** The requester closed the ticket while the run waited on them or a person. */
        CLOSED
    }

    public enum Role { RESOLVER, EXPLORER, CRITIC, REMEDIATION }

    public enum ActionStatus { PENDING_APPROVAL, VERIFIED, UNVERIFIED, FAILED, SKIPPED, BLOCKED, REJECTED }

    public record Step(Role role, String title, String detail, Instant at, long millis) {}

    public static class ActionRecord {
        public String action;
        public String label;
        public Policy.Outcome decision;
        public List<Policy.Check> checks = new ArrayList<>();
        public String reason;
        public ActionStatus status;
        public String detail;
        public String verification;
        public String decidedBy;
        public Instant at;
    }

    /** One research loop: what was searched, how many sources were new, and the score that followed. */
    public record Research(int loop, List<String> queries, long newSources, int score) {}

    public record Handoff(String group, String assigneeId, String assigneeName, String reason) {}

    /** What retrieval found, kept small: the full result is on the ticket page's own search. */
    /**
     * @param fellBack the plan the playbook guided scored too low, so the run researched as usual without it
     */
    public record PlaybookUse(String id, String title, com.resolvedesk.experience.Recognition.Path path, boolean fellBack,
                              String note) {}

    public record Sources(List<String> articles, List<String> incidents, String coveredBy, long millis) {}

    public String id;
    public String ticket;
    public Status status = Status.RUNNING;
    /** Why it ran: "new ticket", "requester replied", "sent by Marcus Chen"… */
    public String trigger;
    public Instant startedAt;
    public Instant updatedAt;
    public Instant finishedAt;
    public TriageService.Triage triage;
    public Sources sources;
    public Plan plan;
    /** Research loops run. */
    public int revisions;
    public List<Research> research = new ArrayList<>();
    public Critique critique;
    public List<ActionRecord> actions = new ArrayList<>();
    public List<Step> steps = new ArrayList<>();
    public Handoff handoff;
    /** Whether the ticket matched a learned playbook, and the path the AI would take. */
    public com.resolvedesk.experience.Recognition recognition;
    /** The playbook this run acted on, or null for the full pipeline. */
    public PlaybookUse playbook;
    /** Model calls made by this run so far, including those inside the search. */
    public int modelCalls;
    /** A Reflex run compared with the full pipeline, when it was picked for a spot check. */
    public com.resolvedesk.experience.ExperienceService.SpotCheck spotCheck;
    /** Model calls the spot check made, kept out of {@link #modelCalls}. */
    public int spotCheckCalls;
    /** True when the run asked the requester a question and waits for their reply. */
    public boolean awaitingReply;
    public String error;

    public boolean open() {
        return status == Status.RUNNING || status == Status.AWAITING_APPROVAL || status == Status.AWAITING_REQUESTER;
    }
}
