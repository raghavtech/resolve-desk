package com.resolvedesk.agent;

import com.resolvedesk.incident.Ticket;

/** Which support group takes a ticket the AI specialist hands off. */
public final class Routing {
    private Routing() {}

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
