package com.resolvedesk.experience;

import java.time.Instant;
import java.util.List;

/**
 * Whether a ticket looks like one the AI has solved before, and which path it would take. In shadow mode this is
 * only recorded; the full pipeline still runs.
 *
 * @param playbookId the closest playbook, or null when none is familiar enough
 * @param margin     how much closer it is than the runner-up
 */
public record Recognition(String playbookId, String title, Playbook.Level level, double similarity, double margin,
                          String runnerUp, List<Check> checks, Path path, String reason, boolean shadow, Instant at) {

    public enum Path {
        /** Apply the playbook's steps without searching. */
        REFLEX,
        /** Search with the playbook as a guide. */
        ASSISTED,
        /** The full pipeline. */
        SLOW
    }

    /** A gut-check: cheap, no model call. */
    public record Check(String name, boolean ok, String detail) {}

    public String headline() {
        String mode = shadow ? " (shadow)" : "";
        return switch (path) {
            case REFLEX -> "Recognised: " + title + mode;
            case ASSISTED -> "Recognised, with a check: " + title + mode;
            case SLOW -> playbookId == null ? "Not a familiar problem" + mode : "Looks like " + title + ", but not trusted" + mode;
        };
    }
}
