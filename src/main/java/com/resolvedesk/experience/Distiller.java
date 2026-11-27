package com.resolvedesk.experience;

import com.resolvedesk.ollama.OllamaClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Writes a playbook's title and steps from the fixes that worked. One model call per new or changed playbook; when
 * the model is off or fails, the latest fix is used as written.
 */
class Distiller {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_CASES = 6;
    static final String SYSTEM = """
            You turn several solved service desk tickets about the same problem into one short playbook that a support
            agent can follow next time. Write only steps that the fixes actually did. When the fixes disagree, follow
            the newest. Don't add checks, follow-ups, escalations or closing steps that no fix mentions, and don't
            invent products, links or numbers. Some details are masked as tokens in square brackets, like [PERSON] or
            [EMAIL]; leave them out.""";

    record Result(String title, String summary, List<Playbook.Step> steps, String by) {}

    private final OllamaClient ollama;

    Distiller(OllamaClient ollama) {
        this.ollama = ollama;
    }

    /** @param model null for no model call */
    Result distill(List<Lesson> successes, String model) {
        List<Lesson> recent = successes.stream()
                .sorted(Comparator.comparing((Lesson l) -> l.resolvedAt, Comparator.nullsFirst(Comparator.naturalOrder())).reversed())
                .limit(MAX_CASES).toList();
        if (model != null && ollama != null) {
            try {
                Result r = parse(ollama.chatJson(model, SYSTEM, prompt(recent), 700));
                if (r != null) {
                    return r;
                }
            } catch (RuntimeException e) {
                // Falls back to the latest fix.
            }
        }
        return rules(recent);
    }

    static String prompt(List<Lesson> recent) {
        StringBuilder b = new StringBuilder("Solved tickets, newest first:\n");
        int i = 1;
        for (Lesson l : recent) {
            b.append("\n").append(i++).append(". Problem: ").append(cut(l.problem, 400)).append("\n   Fix: ").append(cut(fix(l), 700)).append('\n');
        }
        return b + """

                Reply with JSON:
                {"title": "the problem in a few words, like 'VPN won't connect after a laptop refresh'",
                 "summary": "the usual cause and fix, one sentence",
                 "steps": [{"type": "user", "text": "..."}, {"type": "staff", "text": "..."}]}
                "user" steps are done by the person who raised the ticket, on their own device or account. "staff" steps
                are done by the support agent, such as changes in admin consoles, approvals or remote work. Use as few
                steps as the fixes need, usually 2 to 5, in the order they are done.""";
    }

    static Result parse(String reply) {
        JsonNode root;
        try {
            root = JSON.readTree(reply);
        } catch (RuntimeException e) {
            return null;
        }
        String title = root.path("title").asString("").trim();
        List<Playbook.Step> steps = new ArrayList<>();
        for (JsonNode s : root.path("steps")) {
            String text = s.path("text").asString("").trim();
            // A step that copies a masking token is about one person's case, not the general fix.
            if (!text.isEmpty() && !text.matches("(?s).*\\[[A-Z][A-Z _]+].*") && steps.size() < 8) {
                String type = s.path("type").asString("").toLowerCase(Locale.ROOT).startsWith("user") ? "USER" : "STAFF";
                steps.add(new Playbook.Step(type, cut(text, 400)));
            }
        }
        if (title.isEmpty() || steps.isEmpty()) {
            return null;
        }
        return new Result(cut(title, 120), cut(root.path("summary").asString("").trim(), 400), steps, "model");
    }

    /** The latest fix, as written. */
    static Result rules(List<Lesson> recent) {
        Lesson latest = recent.get(0);
        List<Playbook.Step> steps = new ArrayList<>(latest.steps);
        if (steps.isEmpty() && latest.resolution != null) {
            for (String sentence : latest.resolution.split("(?<=[.!?])\\s+")) {
                String s = sentence.trim();
                if (s.length() > 3 && steps.size() < 8) {
                    steps.add(new Playbook.Step("STEP", s));
                }
            }
        }
        String title = latest.problem == null ? "Untitled" : latest.problem.split("\n")[0];
        return new Result(cut(title, 120), "", steps, "rules");
    }

    private static String fix(Lesson l) {
        if (!l.steps.isEmpty()) {
            StringBuilder b = new StringBuilder();
            // Who did each step is known for the AI's own fixes, so the model doesn't have to guess it.
            l.steps.forEach(s -> b.append(switch (s.type()) {
                case "USER" -> "(user) ";
                case "STAFF" -> "(staff) ";
                default -> "";
            }).append(s.text()).append(' '));
            return b.toString().trim();
        }
        return l.resolution == null ? "" : l.resolution;
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
