package com.resolvedesk.incident;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Decides whether a ticket is restricted, from the rules under Privacy > Restricted cases. A person's choice on a
 * ticket ({@link Ticket.Access#manual()}) always wins over the rules.
 */
@Component
public class AccessPolicy {
    private final SettingsService settings;

    public AccessPolicy(SettingsService settings) {
        this.settings = settings;
    }

    /** The ticket with its access worked out from the current rules, unless a person set it. */
    public Ticket apply(Ticket t) {
        if (t.access().manual()) {
            return t;
        }
        Ticket.Access a = classify(t, settings.get().access);
        return a.equals(t.access()) ? t : t.withAccess(a);
    }

    static Ticket.Access classify(Ticket t, AppSettings.Access cfg) {
        if (!cfg.enabled) {
            return Ticket.Access.PUBLIC;
        }
        String text = (t.shortDescription() + "\n" + nz(t.description()) + "\n" + nz(t.resolution())).toLowerCase(Locale.ROOT);
        Set<String> groups = new LinkedHashSet<>();
        List<String> reasons = new ArrayList<>();
        for (AppSettings.AccessRule r : cfg.rules) {
            if (!r.enabled || !inCategory(r, t)) {
                continue;
            }
            for (String phrase : r.phrases) {
                if (phrase != null && !phrase.isBlank() && matches(text, phrase)) {
                    r.groups.stream().filter(g -> g != null && !g.isBlank()).forEach(g -> groups.add(g.trim()));
                    reasons.add(r.name.trim());
                    break;
                }
            }
        }
        return groups.isEmpty() ? Ticket.Access.PUBLIC : new Ticket.Access(true, List.copyOf(groups), reasons, false);
    }

    private static boolean inCategory(AppSettings.AccessRule r, Ticket t) {
        return r.categories.isEmpty() || r.categories.stream().anyMatch(c -> c.trim().equalsIgnoreCase(t.category().name()));
    }

    /** Whole words, so "medical" matches "medical leave" but "disability" doesn't match "accessibility". */
    static boolean matches(String lowerText, String phrase) {
        String p = phrase.trim().toLowerCase(Locale.ROOT);
        return Pattern.compile("(?<![\\p{L}\\d])" + Pattern.quote(p) + "(?![\\p{L}\\d])").matcher(lowerText).find();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
