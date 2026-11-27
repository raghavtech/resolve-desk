package com.resolvedesk.agent;

import com.resolvedesk.incident.Ticket;

/** Which support group takes a ticket the AI specialist hands off. */
public final class Routing {
    private Routing() {}

    /** Every group {@link #group} can return. These can't be deleted while routing sends tickets to them. */
    public static final java.util.Set<String> TARGETS = java.util.Set.of("Service Desk", "Identity & Access",
            "Network Operations", "Messaging", "End User Computing", "HR Operations", "Payroll", "Benefits",
            "Customer Support", "Billing Support");

    public static String group(Ticket.Category category, String subCategory) {
        String s = subCategory == null ? "" : subCategory;
        return switch (category) {
            case IT -> switch (s) {
                case "Account access" -> "Identity & Access";
                case "Network & VPN", "File & storage" -> "Network Operations";
                case "Email & collaboration" -> "Messaging";
                case "Hardware", "Software", "Printing" -> "End User Computing";
                default -> "Service Desk";
            };
            case HR -> switch (s) {
                case "Payroll" -> "Payroll";
                case "Benefits" -> "Benefits";
                default -> "HR Operations";
            };
            case CSM -> "Billing".equals(s) ? "Billing Support" : "Customer Support";
        };
    }
}
