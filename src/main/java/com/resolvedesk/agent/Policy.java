package com.resolvedesk.agent;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.incident.Ticket;
import com.resolvedesk.org.Directory;
import com.resolvedesk.org.Person;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Decides whether an action may run. This is separate from the critic on purpose: a confident plan makes an action
 * eligible, but whether it is allowed depends on who the requester is, the account's state and the settings.
 */
@Component
public class Policy {
    public enum Outcome {
        /** Runs now. */
        AUTO,
        /** Waits for a support person to approve it. */
        APPROVAL,
        /** Not needed, for example the account isn't locked. */
        SKIP,
        /** Not allowed. */
        BLOCKED
    }

    public record Check(String name, boolean ok, String detail) {}

    public record Decision(String action, Outcome outcome, List<Check> checks, String reason) {}

    private final Directory directory;
    private Supplier<Instant> clock = Instant::now;

    public Policy(Directory directory) {
        this.directory = directory;
    }

    void setClock(Supplier<Instant> clock) {
        this.clock = clock;
    }

    static boolean mentions(String text, Person o) {
        if (text == null) {
            return false;
        }
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        return lower.contains(o.name().toLowerCase(java.util.Locale.ROOT)) || lower.contains(o.username())
                || lower.contains(o.email()) || lower.matches("(?s).*\\b" + o.id().toLowerCase(java.util.Locale.ROOT) + "\\b.*");
    }

    public Decision decide(Action action, Ticket t, int score, AppSettings.Agent cfg) {
        return decide(action, t, t.problemText(), score, cfg);
    }

    /** @param requestText the ticket plus the requester's own replies: what they actually asked for */
    public Decision decide(Action action, Ticket t, String requestText, int score, AppSettings.Agent cfg) {
        List<Check> checks = new ArrayList<>();
        AppSettings.ActionMode mode = action.mode(cfg);
        if (mode == AppSettings.ActionMode.OFF) {
            checks.add(new Check("Allowed in settings", false, action.label + " is turned off."));
            return new Decision(action.id, Outcome.BLOCKED, checks, action.label + " is turned off in Settings.");
        }
        checks.add(new Check("Allowed in settings", true, mode == AppSettings.ActionMode.AUTO
                ? "May run automatically" : "Always needs approval"));
        if (!action.appliesTo(t.category())) {
            checks.add(new Check("Category", false, "Only for " + action.categories));
            return new Decision(action.id, Outcome.BLOCKED, checks, "Not available for " + t.category() + " tickets.");
        }
        Person p = directory.get(t.requesterId());
        if (p == null || p.role() == Person.Role.AI) {
            checks.add(new Check("Verified requester", false, "The ticket has no signed-in requester."));
            return new Decision(action.id, Outcome.BLOCKED, checks,
                    "Nobody signed in filed this ticket, so there is no verified account to act on.");
        }
        checks.add(new Check("Verified requester", true, p.name() + " (" + p.id() + ") filed it while signed in. "
                + "The action targets only their account."));
        Directory.Account account = directory.account(p.id());
        if (!account.enabled) {
            checks.add(new Check("Account enabled", false, "The account is disabled."));
            return new Decision(action.id, Outcome.BLOCKED, checks, "The account is disabled, which needs a person.");
        }
        checks.add(new Check("Account enabled", true, "Enabled"));

        switch (action) {
            case UNLOCK_ACCOUNT -> {
                if (!account.locked) {
                    checks.add(new Check("Account is locked", false, "The account isn't locked."));
                    return new Decision(action.id, Outcome.SKIP, checks, "The account isn't locked, so there's nothing to unlock.");
                }
                checks.add(new Check("Account is locked", true, "Locked after " + account.failedAttempts + " failed sign-ins"));
            }
            case SEND_PASSWORD_RESET_LINK -> {
                long recent = directory.resetLinksSince(p.id(), clock.get().minus(Duration.ofDays(1)));
                if (recent >= cfg.maxResetLinksPerDay) {
                    checks.add(new Check("Rate limit", false, recent + " links in the last 24 hours"));
                    return new Decision(action.id, Outcome.BLOCKED, checks,
                            "Already sent " + recent + " reset links today. More may mean someone else is asking.");
                }
                checks.add(new Check("Rate limit", true, recent + " of " + cfg.maxResetLinksPerDay + " links today"));
            }
        }

        // A ticket that names someone else may be asking for their account, which needs a person to check.
        List<String> others = directory.people().stream()
                .filter(o -> !o.id().equals(p.id()) && o.role() != Person.Role.AI)
                .filter(o -> mentions(requestText, o)).map(Person::name).toList();
        checks.add(new Check("Only the requester's account", others.isEmpty(), others.isEmpty()
                ? "The ticket doesn't name anyone else." : "The ticket names " + String.join(", ", others)
                + ". The action would still only touch " + p.name() + "'s account, but a person should confirm."));
        boolean mentioned = action.mentionedIn(requestText);
        checks.add(new Check("Ticket asks for it", mentioned, mentioned ? "The ticket describes this problem."
                : "The ticket doesn't mention this problem, so a person should confirm."));
        boolean confident = score >= cfg.autoMinScore;
        checks.add(new Check("Critic confidence", confident, score + "/5, automatic from " + cfg.autoMinScore));
        if (score < cfg.approvalMinScore) {
            return new Decision(action.id, Outcome.BLOCKED, checks, "The critic scored the plan " + score + "/5.");
        }
        if (mode == AppSettings.ActionMode.AUTO && confident && mentioned && others.isEmpty()) {
            return new Decision(action.id, Outcome.AUTO, checks, "All checks passed.");
        }
        String why = mode != AppSettings.ActionMode.AUTO ? "Settings require approval for this action."
                : !others.isEmpty() ? "The ticket names someone else, so a person should confirm whose account this is."
                : !confident ? "The critic scored the plan " + score + "/5, below " + cfg.autoMinScore + "."
                : "The ticket doesn't clearly ask for it.";
        return new Decision(action.id, Outcome.APPROVAL, checks, why);
    }
}
