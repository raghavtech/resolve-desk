package com.resolvedesk.incident;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * A knowledge article: the company's documented fix for a specific issue. Search uses an article only while it is
 * published, active and not past its valid-to date, so drafts, articles in review and retired articles never reach
 * an employee.
 */
public record Article(String number, Ticket.Category category, State state, boolean active, String title,
                      String symptoms, String cause, String steps, List<String> keywords, String product,
                      String location, String author, List<String> sourceIncidents, Instant createdAt,
                      Instant updatedAt, Instant publishedAt, Instant validTo) {

    public static final String PREFIX = "KB";

    public enum State {
        DRAFT, REVIEW, PUBLISHED, RETIRED;

        public static State parse(String raw) {
            String v = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT).replace(' ', '_');
            return switch (v) {
                case "", "DRAFT", "NEW" -> DRAFT;
                case "REVIEW", "IN_REVIEW", "REVIEWING", "PENDING", "SUBMITTED" -> REVIEW;
                case "PUBLISHED", "PUBLISH", "LIVE" -> PUBLISHED;
                case "RETIRED", "RETIRE", "ARCHIVED", "OUTDATED" -> RETIRED;
                default -> throw new IllegalArgumentException("Unknown article state \"" + raw + "\".");
            };
        }
    }

    /** True when search may use it: published, active, and within its valid-to date. */
    public boolean usableAt(Instant now) {
        return state == State.PUBLISHED && active && (validTo == null || validTo.isAfter(now));
    }

    /** Published and active. The valid-to date is checked at query time, since it expires on its own. */
    boolean publishedAndActive() {
        return state == State.PUBLISHED && active;
    }

    /** What the article is about, which is what a ticket's problem is matched against. */
    public String problemText() {
        StringBuilder b = new StringBuilder(title);
        if (symptoms != null && !symptoms.isBlank()) {
            b.append('\n').append(symptoms);
        }
        if (keywords != null && !keywords.isEmpty()) {
            b.append('\n').append(String.join(", ", keywords));
        }
        return b.toString();
    }

    public Article with(State newState, boolean newActive, Instant newUpdatedAt, Instant newPublishedAt) {
        return new Article(number, category, newState, newActive, title, symptoms, cause, steps, keywords, product,
                location, author, sourceIncidents, createdAt, newUpdatedAt, newPublishedAt, validTo);
    }

    public Article withDates(Instant newCreatedAt, Instant newUpdatedAt, Instant newPublishedAt) {
        return new Article(number, category, state, active, title, symptoms, cause, steps, keywords, product,
                location, author, sourceIncidents, newCreatedAt, newUpdatedAt, newPublishedAt, validTo);
    }
}
