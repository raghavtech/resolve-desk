package com.resolvedesk.org;

import java.util.List;

/** Someone at the company. Usernames are first.last, and email is username@domain. */
public record Person(String id, String name, String title, String department, String location, Role role,
                     String manager, List<String> groups, String username, String email) {

    public enum Role {
        /** Files tickets and sees only their own. */
        EMPLOYEE,
        /** Support staff: works tickets, sees work notes, approves AI actions. */
        AGENT,
        /** Support staff who can also change settings and import data. */
        ADMIN,
        /** The AI specialist. It can't sign in. */
        AI;

        public boolean staff() {
            return this == AGENT || this == ADMIN || this == AI;
        }
    }

    public boolean staff() {
        return role.staff();
    }

    public String firstName() {
        int space = name.indexOf(' ');
        return space < 0 ? name : name.substring(0, space);
    }
}
