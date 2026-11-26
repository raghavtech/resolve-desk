package com.resolvedesk.agent;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.incident.Ticket;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What the remediation agent can do. An action takes no parameters: it always acts on the ticket's signed-in
 * requester, so nothing in the ticket text can point it at someone else's account.
 */
public enum Action {
    UNLOCK_ACCOUNT("unlock_account", "Unlock network account",
            "unlocks the requester's Acme network account. Use it whenever the ticket says the account is locked or locked out",
            "lock|too many (attempts|tries)|can'?t (sign|log) ?in"),
    SEND_PASSWORD_RESET_LINK("send_password_reset_link", "Send password reset link",
            "emails the requester a one-time link to set a new password. Use it when they forgot the password, it expired, "
                    + "or a locked-out requester doesn't know the right password",
            "password|forgot|reset|expired|lock");

    public final String id;
    public final String label;
    public final String description;
    /** Words a ticket asking for this would contain. Without them the action needs a person's approval. */
    final Pattern triggers;
    final Set<Ticket.Category> categories = Set.of(Ticket.Category.IT);

    /**
     * What the resolution notes say it did. No names or addresses: the notes become a searchable past incident, so
     * anything personal here would surface in other people's tickets.
     */
    public String done() {
        return switch (this) {
            case UNLOCK_ACCOUNT -> "Unlocked the requester's network account.";
            case SEND_PASSWORD_RESET_LINK -> "Sent the requester a one-time password reset link to their registered work email.";
        };
    }

    /** True when the ticket says the account is locked, which always makes unlocking part of the fix. */
    public static boolean saysLocked(String text) {
        return text != null && LOCKED.matcher(text).find();
    }

    private static final Pattern LOCKED = Pattern.compile("\\block(ed)?\\s*out\\b|\\blockout\\b|\\b(account|it)( is| was|'s)? locked\\b|\\blocked\\b",
            Pattern.CASE_INSENSITIVE);

    /** What the requester reads about the action once it ran. {email} and {minutes} are filled in. */
    public String toRequester() {
        return switch (this) {
            case UNLOCK_ACCOUNT -> "Unlocked your Acme network account. You can sign in to your laptop and email again.";
            case SEND_PASSWORD_RESET_LINK -> "Sent a password reset link to {email}. It works once and expires in {minutes} "
                    + "minutes. You'll also find it under My account.";
        };
    }

    Action(String id, String label, String description, String triggers) {
        this.id = id;
        this.label = label;
        this.description = description;
        this.triggers = Pattern.compile(triggers, Pattern.CASE_INSENSITIVE);
    }

    public static Action byId(String id) {
        String v = id == null ? "" : id.trim().toLowerCase(Locale.ROOT);
        for (Action a : values()) {
            if (a.id.equals(v)) {
                return a;
            }
        }
        return null;
    }

    public AppSettings.ActionMode mode(AppSettings.Agent cfg) {
        return switch (this) {
            case UNLOCK_ACCOUNT -> cfg.unlockAccount;
            case SEND_PASSWORD_RESET_LINK -> cfg.passwordResetLink;
        };
    }

    public boolean appliesTo(Ticket.Category c) {
        return categories.contains(c);
    }

    public boolean mentionedIn(String text) {
        return text != null && triggers.matcher(text).find();
    }
}
