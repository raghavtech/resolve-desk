package com.resolvedesk.web;

import com.resolvedesk.agent.AgentRun;
import com.resolvedesk.agent.AgentRunStore;
import com.resolvedesk.incident.IncidentIndex;
import com.resolvedesk.incident.Ticket;
import com.resolvedesk.org.Directory;
import com.resolvedesk.org.Person;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Ticket counts for the service desk dashboard, and how the AI specialist is doing. */
@RestController
@RequestMapping("/api/dashboard")
public class DashboardController {
    private final IncidentIndex index;
    private final AgentRunStore runs;
    private final Directory directory;

    public DashboardController(IncidentIndex index, AgentRunStore runs, Directory directory) {
        this.index = index;
        this.runs = runs;
        this.directory = directory;
    }

    public record Day(String date, long opened, long resolved) {}

    public record Row(String key, String label, long newCount, long inProgress, long resolved) {}

    public record Recent(String ticket, String shortDescription, String status, Integer score, Instant at, String handedTo) {}

    @GetMapping
    public Map<String, Object> dashboard(@RequestParam(defaultValue = "14") int days) {
        int span = Math.max(7, Math.min(days, 90));
        List<Ticket> all = index.all();
        Map<String, Object> out = new LinkedHashMap<>();

        Map<String, Long> counts = new LinkedHashMap<>();
        for (Ticket.State s : Ticket.State.values()) {
            counts.put(s.name(), all.stream().filter(t -> t.state() == s).count());
        }
        counts.put("OPEN", counts.get("NEW") + counts.get("IN_PROGRESS"));
        counts.put("DONE", counts.get("RESOLVED") + counts.get("CLOSED"));
        counts.put("TOTAL", (long) all.size());
        out.put("counts", counts);

        List<Row> byCategory = new ArrayList<>();
        for (Ticket.Category c : Ticket.Category.values()) {
            byCategory.add(row(c.name(), c == Ticket.Category.CSM ? "Customer service" : c.name(),
                    all.stream().filter(t -> t.category() == c).toList()));
        }
        out.put("byCategory", byCategory);

        List<Ticket> open = all.stream().filter(t -> !t.state().done()).toList();
        Map<String, Long> byPriority = new LinkedHashMap<>();
        for (Ticket.Priority p : Ticket.Priority.values()) {
            byPriority.put(p.name(), open.stream().filter(t -> t.priority() == p).count());
        }
        byPriority.put("NONE", open.stream().filter(t -> t.priority() == null).count());
        out.put("openByPriority", byPriority);

        Map<String, Long> byGroup = new TreeMap<>();
        open.forEach(t -> byGroup.merge(t.assignmentGroup() == null ? "Unassigned" : t.assignmentGroup(), 1L, Long::sum));
        out.put("openByGroup", byGroup);

        Map<String, Long> byAssignee = new LinkedHashMap<>();
        open.stream().map(t -> {
            Person p = directory.get(t.assignedTo());
            return p == null ? "Unassigned" : p.name();
        }).sorted().forEach(n -> byAssignee.merge(n, 1L, Long::sum));
        out.put("openByAssignee", byAssignee);

        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        List<Day> series = new ArrayList<>();
        for (int i = span - 1; i >= 0; i--) {
            LocalDate d = today.minusDays(i);
            Instant from = d.atStartOfDay().toInstant(ZoneOffset.UTC);
            Instant to = from.plus(1, ChronoUnit.DAYS);
            series.add(new Day(d.toString(),
                    all.stream().filter(t -> !t.openedAt().isBefore(from) && t.openedAt().isBefore(to)).count(),
                    all.stream().filter(t -> t.resolvedAt() != null && !t.resolvedAt().isBefore(from) && t.resolvedAt().isBefore(to)).count()));
        }
        out.put("daily", series);

        // Counts include every ticket; lists that show a ticket's words only show the ones this person may open.
        com.resolvedesk.incident.Viewer me = com.resolvedesk.incident.Viewer.of(com.resolvedesk.auth.CurrentUser.get());
        out.put("oldestOpen", open.stream().filter(me::canSee).sorted(Comparator.comparing(Ticket::openedAt)).limit(5).toList());
        out.put("ai", ai(all));
        return out;
    }

    private Map<String, Object> ai(List<Ticket> all) {
        List<AgentRun> latest = runs.latestAll();
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (AgentRun.Status s : AgentRun.Status.values()) {
            byStatus.put(s.name(), latest.stream().filter(r -> r.status == s).count());
        }
        out.put("tickets", latest.size());
        out.put("byStatus", byStatus);
        long resolvedByAi = all.stream().filter(t -> t.state().done() && Directory.AI_ID.equals(t.assignedTo())).count();
        long finished = byStatus.get("RESOLVED") + byStatus.get("HANDED_OFF") + byStatus.get("FAILED");
        out.put("resolvedByAi", resolvedByAi);
        out.put("resolutionRate", finished == 0 ? null : (double) byStatus.get("RESOLVED") / finished);
        out.put("averageScore", latest.stream().filter(r -> r.critique != null).mapToInt(r -> r.critique.score()).average().stream().boxed().findFirst().orElse(null));
        Map<Integer, Long> scores = new TreeMap<>();
        for (int i = 1; i <= 5; i++) {
            scores.put(i, 0L);
        }
        latest.stream().filter(r -> r.critique != null).forEach(r -> scores.merge(r.critique.score(), 1L, Long::sum));
        out.put("scores", scores);
        Map<String, Long> actions = new LinkedHashMap<>();
        for (AgentRun r : latest) {
            for (AgentRun.ActionRecord a : r.actions) {
                if (a.status == AgentRun.ActionStatus.VERIFIED) {
                    actions.merge(a.label, 1L, Long::sum);
                }
            }
        }
        out.put("actions", actions);
        Map<String, Ticket> tickets = new LinkedHashMap<>();
        all.forEach(t -> tickets.put(t.number(), t));
        out.put("recent", latest.stream().sorted(Comparator.comparing((AgentRun r) -> r.updatedAt).reversed()).limit(8)
                .map(r -> new Recent(r.ticket, tickets.containsKey(r.ticket) ? shown(tickets.get(r.ticket)) : null,
                        r.status.name(), r.critique == null ? null : r.critique.score(), r.updatedAt,
                        r.handoff == null ? null : r.handoff.assigneeName() != null ? r.handoff.assigneeName() : r.handoff.group()))
                .toList());
        return out;
    }

    private static Row row(String key, String label, List<Ticket> ts) {
        return new Row(key, label, ts.stream().filter(t -> t.state() == Ticket.State.NEW).count(),
                ts.stream().filter(t -> t.state() == Ticket.State.IN_PROGRESS).count(),
                ts.stream().filter(t -> t.state().done()).count());
    }

    private static String shown(Ticket t) {
        return com.resolvedesk.incident.Viewer.of(com.resolvedesk.auth.CurrentUser.get()).canSee(t)
                ? t.shortDescription() : "Restricted case";
    }
}
