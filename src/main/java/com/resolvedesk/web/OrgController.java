package com.resolvedesk.web;

import com.resolvedesk.auth.CurrentUser;
import com.resolvedesk.incident.IncidentIndex;
import com.resolvedesk.incident.Ticket;
import com.resolvedesk.org.Directory;
import com.resolvedesk.org.Person;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The company directory for support staff, with each person's simulated network account. */
@RestController
@RequestMapping("/api/org")
public class OrgController {
    private final Directory directory;
    private final IncidentIndex index;

    public OrgController(Directory directory, IncidentIndex index) {
        this.directory = directory;
        this.index = index;
    }

    public record PersonView(Person person, Directory.Account account, long openAssigned) {}

    public record GroupView(String name, String category, String description, List<String> members, boolean includesAi,
                            long open) {}

    @GetMapping
    public Map<String, Object> org() {
        List<PersonView> people = new ArrayList<>();
        for (Person p : directory.people()) {
            people.add(new PersonView(p, p.role() == Person.Role.AI ? null : directory.account(p.id()),
                    index.count(new IncidentIndex.Filter(null, Ticket.State.IN_PROGRESS, null, p.id()))
                            + index.count(new IncidentIndex.Filter(null, Ticket.State.NEW, null, p.id()))));
        }
        List<GroupView> groups = new ArrayList<>();
        for (Directory.Group g : directory.groups()) {
            List<String> members = new ArrayList<>(directory.members(g.name()).stream().map(Person::id).toList());
            boolean ai = directory.ai().groups().contains(g.name());
            groups.add(new GroupView(g.name(), g.category(), g.description(), members, ai, 0));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("company", directory.company());
        out.put("domain", directory.domain());
        out.put("departments", directory.departments());
        out.put("groups", groups);
        out.put("people", people);
        return out;
    }

    /** For demos: locks someone's network account as if they mistyped the password five times. */
    @PostMapping("/accounts/{id}/lock")
    public Directory.Account lock(@PathVariable String id) {
        return directory.failSignIns(id, Directory.LOCKOUT_THRESHOLD);
    }

    @PostMapping("/accounts/{id}/unlock")
    public Directory.Account unlock(@PathVariable String id) {
        directory.unlock(id, CurrentUser.get().name());
        return directory.account(id);
    }

    @PostMapping("/accounts/{id}/enabled/{enabled}")
    public Directory.Account enable(@PathVariable String id, @PathVariable boolean enabled) {
        directory.setEnabled(id, enabled);
        return directory.account(id);
    }

    /** Unlocks every account and clears the simulated inbox and reset links. */
    @PostMapping("/reset")
    public Map<String, Boolean> reset() {
        directory.reset();
        return Map.of("ok", true);
    }
}
