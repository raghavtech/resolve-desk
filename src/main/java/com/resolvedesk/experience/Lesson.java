package com.resolvedesk.experience;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * One resolved ticket remembered as experience: the problem, what fixed it, and whether the fix held. Text is
 * PII-masked when the lesson is recorded, and restricted tickets never become lessons.
 */
public class Lesson {
    public enum Verdict {
        /** Resolved, still inside the hold window. Not counted yet. */
        PENDING,
        /** The requester confirmed the fix. */
        CONFIRMED,
        /** Resolved and not reopened within the hold window. */
        HELD,
        /** Reopened, or the requester said the steps didn't fix it. */
        REOPENED;

        public boolean success() {
            return this == CONFIRMED || this == HELD;
        }
    }

    public enum By { AI, STAFF }

    public String id;
    public String ticket;
    public String category;
    public String subCategory;
    public String product;
    public String location;
    /** Internal only, for the "already reopened once" gut-check. Never shown. */
    public String requesterId;
    public String problem;
    public String resolution;
    public List<Playbook.Step> steps = new ArrayList<>();
    /** Articles and incidents the fix was built from. */
    public List<String> sources = new ArrayList<>();
    public By by;
    /** A person resolved it after the AI handed it off: the AI learns from a colleague. */
    public boolean afterHandoff;
    /** Imported from tickets resolved before experience was recorded. */
    public boolean fromHistory;
    public Verdict verdict = Verdict.PENDING;
    public Instant resolvedAt;
    public Instant verdictAt;
    /** The playbook the AI recognised for this ticket before resolving it, whether or not it acted on it. */
    public String recognised;
    public Recognition.Path recognisedPath;
    /** Automated actions the AI's run ran and verified, by action id. */
    public List<String> actions = new ArrayList<>();
    /** The playbook the AI's run acted on, if any. */
    public String usedPlaybook;
    /** The playbook's plan scored too low, so the run researched as usual. */
    public boolean fellBack;
    /** The playbook consolidation put it in, if any. */
    public String playbookId;
    /** A change event that took effect after this fix, so it no longer teaches anything. */
    public String outdatedBy;
    public float[] vector;

    public boolean counted() {
        return verdict != Verdict.PENDING;
    }
}
