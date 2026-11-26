package com.resolvedesk.incident;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * Reads ticket exports as JSON (an array, or {"tickets": [...]}) or CSV with a header row. Column names are matched
 * loosely, so ServiceNow-style exports (short_description, close_notes, sys_created_on) load without editing.
 */
public final class TicketImporter {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_ERRORS = 20;

    private TicketImporter() {}

    public record Result(List<Ticket> tickets, int rows, List<String> errors) {}

    private static final Map<String, String> ALIASES = new HashMap<>();

    static {
        alias("number", "number", "id", "ticket", "ticketnumber", "incident", "incidentnumber");
        alias("category", "category", "type", "tickettype", "department", "desk");
        alias("state", "state", "status", "incidentstate");
        alias("short", "shortdescription", "short", "title", "subject", "summary");
        alias("description", "description", "details", "body", "comments");
        alias("resolution", "resolution", "resolutionnotes", "closenotes", "resolutionsteps", "fix", "solution");
        alias("group", "assignmentgroup", "group", "team", "assignedgroup");
        alias("product", "product", "service", "businessservice", "application", "ci", "cmdbci", "configurationitem");
        alias("subcategory", "subcategory", "subcat");
        alias("priority", "priority", "urgency");
        alias("location", "location", "region", "site", "office", "country");
        alias("requester", "requester", "caller", "callerid", "openedby", "employee", "customer");
        alias("opened", "openedat", "opened", "created", "createdat", "syscreatedon", "openedon");
        alias("resolved", "resolvedat", "resolved", "closedat", "closed", "resolvedon", "closedon");
    }

    private static void alias(String field, String... names) {
        for (String n : names) {
            ALIASES.put(n, field);
        }
    }

    private static String key(String raw) {
        return ALIASES.get(raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""));
    }

    public static Result read(String filename, String content, Function<Ticket.Category, String> numberFor, Instant now) {
        String trimmed = content.stripLeading();
        boolean json = filename != null && filename.toLowerCase(Locale.ROOT).endsWith(".json")
                || trimmed.startsWith("[") || trimmed.startsWith("{");
        List<Map<String, String>> rows = json ? jsonRows(trimmed) : csvRows(content);
        List<Ticket> tickets = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            try {
                tickets.add(toTicket(rows.get(i), numberFor, now));
            } catch (RuntimeException e) {
                if (errors.size() < MAX_ERRORS) {
                    errors.add("Row " + (i + 1) + ": " + e.getMessage());
                }
            }
        }
        return new Result(tickets, rows.size(), errors);
    }

    static Ticket toTicket(Map<String, String> row, Function<Ticket.Category, String> numberFor, Instant now) {
        String shortDescription = blankToNull(row.get("short"));
        if (shortDescription == null) {
            throw new IllegalArgumentException("short description is missing.");
        }
        Ticket.Category category = Ticket.Category.parse(row.getOrDefault("category", "IT"));
        String resolution = blankToNull(row.get("resolution"));
        Instant resolved = date(row.get("resolved"));
        Instant opened = date(row.get("opened"));
        if (opened == null) {
            opened = resolved != null ? resolved : now;
        }
        String rawState = row.get("state");
        Ticket.State state = rawState == null || rawState.isBlank()
                ? (resolution != null && resolved != null ? Ticket.State.RESOLVED : Ticket.State.NEW)
                : Ticket.State.parse(rawState);
        if (state.done() && resolved == null) {
            resolved = opened;
        }
        String number = blankToNull(row.get("number"));
        return new Ticket(number != null ? number : numberFor.apply(category), category, state, shortDescription,
                blankToNull(row.get("description")), resolution, blankToNull(row.get("group")),
                blankToNull(row.get("product")), blankToNull(row.get("location")),
                blankToNull(row.get("requester")), opened, state.done() ? resolved : null,
                blankToNull(row.get("subcategory")), Ticket.Priority.parse(row.get("priority")), null, null);
    }

    private static List<Map<String, String>> jsonRows(String content) {
        JsonNode root;
        try {
            root = JSON.readTree(content);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("The file isn't valid JSON: " + e.getMessage());
        }
        JsonNode array = root.isArray() ? root : root.path("tickets");
        if (!array.isArray()) {
            throw new IllegalArgumentException("Expected a JSON array of tickets, or an object with a \"tickets\" array.");
        }
        List<Map<String, String>> rows = new ArrayList<>();
        for (JsonNode node : array) {
            Map<String, String> row = new HashMap<>();
            for (var e : node.properties()) {
                String field = key(e.getKey());
                if (field != null && !e.getValue().isNull()) {
                    row.put(field, e.getValue().isString() ? e.getValue().asString() : e.getValue().toString());
                }
            }
            rows.add(row);
        }
        return rows;
    }

    static List<Map<String, String>> csvRows(String content) {
        List<List<String>> records = csvRecords(content);
        if (records.isEmpty()) {
            return List.of();
        }
        List<String> header = records.get(0).stream().map(h -> key(h.trim())).toList();
        if (!header.contains("short")) {
            throw new IllegalArgumentException("The CSV header needs a short_description (or title/subject) column.");
        }
        List<Map<String, String>> rows = new ArrayList<>();
        for (List<String> r : records.subList(1, records.size())) {
            Map<String, String> row = new HashMap<>();
            for (int i = 0; i < Math.min(header.size(), r.size()); i++) {
                if (header.get(i) != null) {
                    row.put(header.get(i), r.get(i));
                }
            }
            rows.add(row);
        }
        return rows;
    }

    /** RFC 4180: quoted fields may hold commas, newlines and doubled quotes. The first record is the header. */
    static List<List<String>> csvRecords(String content) {
        List<List<String>> records = new ArrayList<>();
        List<String> record = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        String text = content.startsWith("﻿") ? content.substring(1) : content;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    field.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                record.add(field.toString());
                field.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                record.add(field.toString());
                field.setLength(0);
                if (!(record.size() == 1 && record.get(0).isEmpty())) {
                    records.add(record);
                }
                record = new ArrayList<>();
            } else {
                field.append(c);
            }
        }
        if (field.length() > 0 || !record.isEmpty()) {
            record.add(field.toString());
            records.add(record);
        }
        return records;
    }

    private static final List<DateTimeFormatter> LOCAL_FORMATS = List.of(
            DateTimeFormatter.ISO_LOCAL_DATE_TIME,
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
            DateTimeFormatter.ofPattern("M/d/yyyy H:mm[:ss]"));

    /** ISO instants, local date-times (taken as UTC), plain dates, or epoch milliseconds. */
    static Instant date(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.trim();
        if (v.matches("\\d{12,14}")) {
            return Instant.ofEpochMilli(Long.parseLong(v));
        }
        try {
            return java.time.OffsetDateTime.parse(v).toInstant();
        } catch (DateTimeParseException ignored) {
            // Try the next format.
        }
        for (DateTimeFormatter f : LOCAL_FORMATS) {
            try {
                return LocalDateTime.parse(v, f).toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException ignored) {
                // Try the next format.
            }
        }
        for (String pattern : List.of("yyyy-MM-dd", "M/d/yyyy")) {
            try {
                return LocalDate.parse(v, DateTimeFormatter.ofPattern(pattern)).atStartOfDay().toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException ignored) {
                // Try the next format.
            }
        }
        throw new IllegalArgumentException("unrecognized date \"" + v + "\".");
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
