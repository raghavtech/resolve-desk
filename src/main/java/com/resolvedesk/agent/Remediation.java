package com.resolvedesk.agent;

import com.resolvedesk.incident.Ticket;
import com.resolvedesk.org.Directory;
import com.resolvedesk.org.Person;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Runs actions against the (simulated) directory, then checks they worked. Every action reads its target from the
 * ticket's requester id and nothing else.
 */
@Component
public class Remediation {
    /**
     * @param ok           the action ran
     * @param verified     a separate read afterwards confirmed the result
     */
    public record Result(boolean ok, String detail, boolean verified, String verification) {}

    private final Directory directory;

    public Remediation(Directory directory) {
        this.directory = directory;
    }

    public Result run(Action action, Ticket t, String by, Duration linkValidity) {
        Person p = directory.get(t.requesterId());
        if (p == null) {
            return new Result(false, "The ticket has no requester account.", false, null);
        }
        try {
            return switch (action) {
                case UNLOCK_ACCOUNT -> {
                    boolean changed = directory.unlock(p.id(), by);
                    Directory.Account after = directory.account(p.id());
                    yield new Result(true, changed ? "Unlocked " + p.username() + "." : p.username() + " was already unlocked.",
                            !after.locked, after.locked ? "The account still shows as locked." : "The account now shows as unlocked.");
                }
                case SEND_PASSWORD_RESET_LINK -> {
                    Directory.ResetLink link = directory.sendResetLink(p.id(), linkValidity, t.number());
                    boolean ok = directory.resetLinkActive(link.token);
                    yield new Result(true, "Sent a one-time link to " + p.email() + ", valid for "
                            + linkValidity.toMinutes() + " minutes.", ok,
                            ok ? "The link is active and waiting in their inbox." : "The link isn't active.");
                }
            };
        } catch (RuntimeException e) {
            return new Result(false, "Failed: " + e.getMessage(), false, null);
        }
    }
}
