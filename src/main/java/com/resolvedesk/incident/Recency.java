package com.resolvedesk.incident;

import java.time.Duration;
import java.time.Instant;

/**
 * Time decay for resolved incidents. A fix loses half its recency credit every half-life, because tools, policies
 * and systems change and an old resolution may no longer apply.
 *
 * <pre>
 *   recency = 0.5 ^ (ageDays / halfLifeDays)                    1.0 today, 0.5 after one half-life
 *   final   = relevance * ((1 - weight) + weight * recency)
 * </pre>
 *
 * The adjustment multiplies relevance instead of adding to it, so a recent but unrelated ticket can never beat a
 * real match: with weight 0.5, the oldest incident keeps half its relevance and the newest keeps all of it.
 */
public final class Recency {
    private Recency() {}

    public static double ageDays(Instant resolvedAt, Instant now) {
        // A resolution dated in the future (clock skew, bad import) counts as brand new rather than as a bonus.
        return Math.max(0, Duration.between(resolvedAt, now).toMillis() / 86_400_000.0);
    }

    public static double decay(double ageDays, double halfLifeDays) {
        return Math.pow(0.5, ageDays / halfLifeDays);
    }

    public static double combine(double relevance, double recency, double weight) {
        return relevance * ((1 - weight) + weight * recency);
    }
}
