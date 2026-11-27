package com.resolvedesk.incident;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * A ticket from the IT, HR or customer service desk. Only resolved tickets with resolution notes are searched.
 *
 * @param access who may see it: public, or restricted to some support groups (see {@link Viewer})
 */
public record Ticket(String number, Category category, State state, String shortDescription, String description,
                     String resolution, String assignmentGroup, String product, String location, String requester,
                     Instant openedAt, Instant resolvedAt, String subCategory, Priority priority, String requesterId,
                     String assignedTo, Access access) {

    public Ticket {
        access = access == null ? Access.PUBLIC : access;
    }

    /** A public ticket. */
    public Ticket(String number, Category category, State state, String shortDescription, String description,
                  String resolution, String assignmentGroup, String product, String location, String requester,
                  Instant openedAt, Instant resolvedAt, String subCategory, Priority priority, String requesterId,
                  String assignedTo) {
        this(number, category, state, shortDescription, description, resolution, assignmentGroup, product, location,
                requester, openedAt, resolvedAt, subCategory, priority, requesterId, assignedTo, Access.PUBLIC);
    }

    /**
     * Sensitive cases (medical, conduct, pay disputes) are restricted: only the requester, the assignee and members
     * of {@code groups} see them, in ticket lists and in every search, including the AI specialist's.
     *
     * @param reasons the rules that restricted it, or "Set by <name>" when a person did
     * @param manual  set by a person, so the rules no longer change it
     */
    public record Access(boolean restricted, List<String> groups, List<String> reasons, boolean manual) {
        public static final Access PUBLIC = new Access(false, List.of(), List.of(), false);

        public Access {
            groups = groups == null ? List.of() : List.copyOf(groups);
            reasons = reasons == null ? List.of() : List.copyOf(reasons);
        }
    }

    public Ticket withAccess(Access newAccess) {
        return new Ticket(number, category, state, shortDescription, description, resolution, assignmentGroup, product,
                location, requester, openedAt, resolvedAt, subCategory, priority, requesterId, assignedTo, newAccess);
    }

    public Ticket withOutcome(State newState, String newResolution, String group, Instant newResolvedAt) {
        return new Ticket(number, category, newState, shortDescription, description, newResolution, group, product,
                location, requester, openedAt, newResolvedAt, subCategory, priority, requesterId, assignedTo, access);
    }

    public Ticket withDates(Instant newOpenedAt, Instant newResolvedAt) {
        return new Ticket(number, category, state, shortDescription, description, resolution, assignmentGroup, product,
                location, requester, newOpenedAt, newResolvedAt, subCategory, priority, requesterId, assignedTo, access);
    }

    /** Who is working on it: a support group and, optionally, one person or the AI specialist in it. */
    public Ticket withAssignment(State newState, String group, String assignee) {
        return new Ticket(number, category, newState, shortDescription, description, resolution, group, product,
                location, requester, openedAt, resolvedAt, subCategory, priority, requesterId, assignee, access);
    }

    public Ticket withTriage(String newSubCategory, Priority newPriority) {
        return new Ticket(number, category, state, shortDescription, description, resolution, assignmentGroup, product,
                location, requester, openedAt, resolvedAt, newSubCategory, newPriority, requesterId, assignedTo, access);
    }

    /** ITIL-style priority, from impact and urgency. */
    public enum Priority {
        P1("Critical"), P2("High"), P3("Moderate"), P4("Low");

        public final String label;

        Priority(String label) {
            this.label = label;
        }

        /** Accepts "P2", "2", "2 - High" and "High". Blank or unknown gives null, since priority is optional. */
        public static Priority parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String v = raw.trim().toUpperCase(Locale.ROOT);
            for (Priority p : values()) {
                if (v.equals(p.name()) || v.startsWith(p.name().substring(1)) || v.contains(p.label.toUpperCase(Locale.ROOT))) {
                    return p;
                }
            }
            return null;
        }
    }

    public enum Category {
        IT("INC"), HR("HRC"), CSM("CS");

        public final String prefix;

        Category(String prefix) {
            this.prefix = prefix;
        }

        public static Category parse(String raw) {
            String v = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
            return switch (v) {
                case "IT", "INCIDENT", "INC" -> IT;
                case "HR", "HRC", "HUMAN RESOURCES" -> HR;
                case "CSM", "CS", "CUSTOMER SERVICE", "CUSTOMER" -> CSM;
                default -> throw new IllegalArgumentException("Unknown category \"" + raw + "\". Use IT, HR or CSM.");
            };
        }
    }

    public enum State {
        NEW, IN_PROGRESS, RESOLVED, CLOSED;

        public boolean done() {
            return this == RESOLVED || this == CLOSED;
        }

        public static State parse(String raw) {
            String v = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT).replace(' ', '_').replace('-', '_');
            return switch (v) {
                case "", "NEW", "OPEN" -> NEW;
                case "IN_PROGRESS", "WORK_IN_PROGRESS", "ON_HOLD", "ASSIGNED" -> IN_PROGRESS;
                case "RESOLVED" -> RESOLVED;
                case "CLOSED", "CLOSED_COMPLETE", "COMPLETE", "DONE" -> CLOSED;
                default -> throw new IllegalArgumentException("Unknown state \"" + raw + "\".");
            };
        }
    }

    /** True when this ticket can teach the search something: it is finished and says how. */
    public boolean searchable() {
        return state.done() && resolvedAt != null && resolution != null && !resolution.isBlank();
    }

    /** The text that describes the problem, which is what a new ticket is matched against. */
    public String problemText() {
        return description == null || description.isBlank() ? shortDescription : shortDescription + "\n" + description;
    }
}
