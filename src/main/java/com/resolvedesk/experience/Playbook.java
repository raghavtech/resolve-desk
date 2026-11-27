package com.resolvedesk.experience;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Know-how condensed from lessons about the same problem: how to recognise it, what fixes it, and how often that
 * fix has worked. Trust is earned from the track record, never assumed.
 */
public class Playbook {
    public enum Level {
        /** Too little experience: the AI runs its full pipeline. */
        LEARNING,
        /** The playbook guides a full search: no query rewriting, no research loops. */
        ASSISTED,
        /** The AI applies the playbook's steps without searching. The policy gate still runs. */
        REFLEX
    }

    public enum Status {
        ACTIVE,
        /** A change event or a run of failures took it out of use until it is relearned. */
        SUSPENDED,
        /** A person took it out of use. */
        RETIRED
    }

    /** @param type USER (the requester does it), STAFF (support does it) or STEP (not yet known) */
    public record Step(String type, String text) {}

    /**
     * The nearest other playbook, and words from its cases that never appear in this one's. A ticket that mentions
     * them probably belongs there instead.
     */
    public record Neighbour(String id, String title, double similarity, List<String> terms) {}

    public String id;
    public String title;
    public String summary;
    public String category;
    public String product;
    public Level level = Level.LEARNING;
    /** Its record qualifies for Reflex, but Reflex needs a person's approval. */
    public boolean readyForReflex;
    public String levelReason;
    public Status status = Status.ACTIVE;
    public String statusReason;
    public String approvedBy;
    public Instant approvedAt;
    public float[] centroid;
    /** How far its least typical successful case sits from the centre, as a similarity. */
    public double radius;
    public List<String> cues = new ArrayList<>();
    public Neighbour neighbour;
    public List<Step> steps = new ArrayList<>();
    public List<String> sources = new ArrayList<>();
    /** Automated actions the AI ran in at least half of its own successful fixes, by action id. */
    public List<String> actions = new ArrayList<>();
    /**
     * A person edited the steps or actions. From then on consolidation keeps updating the record but never rewrites
     * them, until someone resets the playbook to its learned steps.
     */
    public String editedBy;
    public Instant editedAt;
    /** A spot check disagreed with it: held at Assisted until a person approves it again. */
    public String reviewReason;
    public Instant reviewSince;
    public List<String> lessonIds = new ArrayList<>();
    /** The successful lessons the steps were written from. They're rewritten when this set changes. */
    public List<String> distilledFrom = new ArrayList<>();
    /** "model" or "rules". */
    public String distilledBy;
    public int successes;
    public int failures;
    public int confirmed;
    public Instant lastUsed;
    public Instant createdAt;
    public Instant updatedAt;

    public double successRate() {
        int n = successes + failures;
        return n == 0 ? 0 : (double) successes / n;
    }
}
