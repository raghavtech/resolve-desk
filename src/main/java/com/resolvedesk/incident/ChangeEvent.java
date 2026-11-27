package com.resolvedesk.incident;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Something that changed in the environment, such as a tool replaced or a policy rewritten, which makes fixes from
 * before it unreliable. Time decay only guesses at this; a change event says it outright, so a three-week-old fix
 * that a change made obsolete yesterday is demoted too.
 *
 * <p>A change applies to an incident resolved before its date when every scope it names matches: the same product,
 * the same location, and at least one of its terms in the incident's text. A change with no location is global.
 * It needs a product or terms, so one change can't demote everything.
 *
 * @param effectiveAt when the change took effect
 * @param terms       words or phrases the affected records mention, such as "AnyConnect" or "ADP"; empty means any
 */
public record ChangeEvent(String id, Instant effectiveAt, String title, String description, String product,
                          String location, List<String> terms, Instant createdAt, String createdBy) {

    public ChangeEvent {
        terms = terms == null ? List.of() : terms;
    }

    /** True when this change makes a record of this product and location, dated {@code at}, outdated. */
    public boolean outdates(Instant at, String product, String location, String text) {
        if (at == null || !at.isBefore(effectiveAt)) {
            return false;
        }
        if (this.product != null && !same(this.product, product)) {
            return false;
        }
        if (this.location != null && !same(this.location, location)) {
            return false;
        }
        if (terms.isEmpty()) {
            return true;
        }
        String haystack = text == null ? "" : text.toLowerCase(Locale.ROOT);
        return terms.stream().anyMatch(t -> haystack.contains(t.toLowerCase(Locale.ROOT)));
    }

    public boolean outdates(Ticket t) {
        return t.resolvedAt() != null && outdates(t.resolvedAt(), t.product(), t.location(),
                t.shortDescription() + "\n" + (t.description() == null ? "" : t.description()) + "\n"
                        + (t.resolution() == null ? "" : t.resolution()));
    }

    /** An article counts as updated before the change, so someone should check it still applies. */
    public boolean outdates(Article a) {
        return outdates(a.updatedAt(), a.product(), a.location(), a.title() + "\n" + nz(a.symptoms()) + "\n"
                + nz(a.cause()) + "\n" + a.steps() + "\n" + String.join(" ", a.keywords()));
    }

    private static boolean same(String a, String b) {
        String kb = LuceneStore.key(b);
        return kb != null && kb.equals(LuceneStore.key(a));
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** The first change after {@code at} that applies, which is the one that made the record outdated. */
    static ChangeEvent first(List<ChangeEvent> changes, java.util.function.Predicate<ChangeEvent> applies) {
        ChangeEvent best = null;
        for (ChangeEvent c : changes) {
            if (applies.test(c) && (best == null || c.effectiveAt().isBefore(best.effectiveAt()))) {
                best = c;
            }
        }
        return best;
    }
}
