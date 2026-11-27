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
    private final com.resolvedesk.org.AvatarStore avatars;
    private final com.resolvedesk.call.PinStore pins;

    public OrgController(Directory directory, IncidentIndex index, com.resolvedesk.org.AvatarStore avatars,
                         com.resolvedesk.call.PinStore pins) {
        this.directory = directory;
        this.index = index;
        this.avatars = avatars;
        this.pins = pins;
    }

    /**
     * @param roles      the person's effective roles, by id
     * @param directRole the role given to them directly, before what their groups add
     */
    public record PersonView(Person person, Directory.Account account, long openAssigned, String avatar, List<String> roles,
                             boolean active, Person.Role directRole) {}

    public record GroupView(String name, String category, String description, List<String> members, boolean includesAi,
                            long open, String manager, List<String> roles) {}

    /**
     * A role someone has, and where it comes from, as service desk tools show it.
     *
     * @param sources "Everyone", "Assigned directly", "Group: Service Desk", "Included in Admin" or "System"
     */
    public record RoleGrant(String id, String name, String description, List<String> sources) {}

    public record Membership(String group, String category, boolean manager, boolean member) {}

    public record PersonDetail(PersonView view, Person manager, List<Person> reports, List<Membership> groups,
                               List<RoleGrant> roles, long openRequested, String departmentName) {}

    public record GroupDetail(GroupView group, Person manager, List<PersonView> members, List<Directory.RoleInfo> roles,
                              Map<String, Long> openByState) {}

    @GetMapping
    public Map<String, Object> org() {
        List<PersonView> people = new ArrayList<>();
        for (Person p : directory.people()) {
            people.add(view(p));
        }
        List<Ticket> open = index.all().stream().filter(t -> !t.state().done()).toList();
        List<GroupView> groups = new ArrayList<>();
        for (Directory.Group g : directory.groups()) {
            groups.add(view(g, open));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("company", directory.company());
        out.put("domain", directory.domain());
        out.put("departments", directory.departments());
        out.put("groups", groups);
        out.put("people", people);
        return out;
    }

    public record PersonMatch(String id, String name, String title, String department, String email, String avatar, boolean member) {}

    /**
     * Finds active people by name, employee ID, title or email, for pickers that can't list a whole company.
     * With a group, says who's already in it.
     */
    @GetMapping("/people/search")
    public List<PersonMatch> search(@org.springframework.web.bind.annotation.RequestParam(defaultValue = "") String q,
                                    @org.springframework.web.bind.annotation.RequestParam(required = false) String group,
                                    @org.springframework.web.bind.annotation.RequestParam(defaultValue = "20") int limit) {
        String needle = q.trim().toLowerCase(java.util.Locale.ROOT);
        String[] words = needle.isEmpty() ? new String[0] : needle.split("\\s+");
        return directory.people().stream()
                .filter(p -> p.role() != Person.Role.AI && directory.active(p.id()))
                .filter(p -> {
                    String hay = (p.name() + " " + p.id() + " " + p.title() + " " + p.email() + " " + p.username()).toLowerCase(java.util.Locale.ROOT);
                    for (String w : words) {
                        if (!hay.contains(w)) {
                            return false;
                        }
                    }
                    return true;
                })
                // Names that start with what was typed come first.
                .sorted(java.util.Comparator.<Person, Boolean>comparing(p -> !p.name().toLowerCase(java.util.Locale.ROOT).startsWith(needle))
                        .thenComparing(Person::name))
                .limit(Math.max(1, Math.min(limit, 50)))
                .map(p -> new PersonMatch(p.id(), p.name(), p.title(), p.department(), p.email(), avatars.version(p.id()),
                        group != null && p.groups().stream().anyMatch(g -> g.equalsIgnoreCase(group))))
                .toList();
    }

    /** One person: profile, manager and reports, groups, and each role with where it comes from. */
    @GetMapping("/people/{id}")
    public PersonDetail person(@PathVariable String id) {
        Person p = directory.get(id);
        if (p == null) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "No such person.");
        }
        List<Membership> groups = new ArrayList<>();
        for (Directory.Group g : directory.groups()) {
            boolean member = p.groups().contains(g.name()), manages = id.equals(g.manager());
            if (member || manages) {
                groups.add(new Membership(g.name(), g.category(), manages, member));
            }
        }
        String dept = directory.departments().stream().filter(d -> d.id().equals(p.department())).map(Directory.Department::name)
                .findFirst().orElse(p.department());
        return new PersonDetail(view(p), p.manager() == null ? null : directory.get(p.manager()),
                directory.people().stream().filter(x -> id.equals(x.manager())).toList(), groups, grants(p),
                index.count(new IncidentIndex.Filter(null, Ticket.State.IN_PROGRESS, id, null))
                        + index.count(new IncidentIndex.Filter(null, Ticket.State.NEW, id, null)), dept);
    }

    /** One group: manager, the roles it grants, its members and its open tickets by state. */
    @GetMapping("/groups/{name}")
    public GroupDetail group(@PathVariable String name) {
        Directory.Group g = directory.groups().stream().filter(x -> x.name().equalsIgnoreCase(name)).findFirst()
                .orElseThrow(() -> new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "No such group."));
        List<Ticket> open = index.all().stream().filter(t -> !t.state().done() && g.name().equalsIgnoreCase(t.assignmentGroup())).toList();
        Map<String, Long> byState = new LinkedHashMap<>();
        for (Ticket.State st : List.of(Ticket.State.NEW, Ticket.State.IN_PROGRESS)) {
            byState.put(st.name(), open.stream().filter(t -> t.state() == st).count());
        }
        List<Person> members = new ArrayList<>(directory.allMembers(g.name()));
        if (directory.ai().groups().contains(g.name())) {
            members.add(0, directory.ai());
        }
        return new GroupDetail(view(g, open), g.manager() == null ? null : directory.get(g.manager()),
                members.stream().map(this::view).toList(),
                Directory.ROLES.stream().filter(r -> g.roles().contains(r.id())).toList(), byState);
    }

    private PersonView view(Person p) {
        return new PersonView(p, p.role() == Person.Role.AI ? null : directory.account(p.id()), openAssigned(p.id()),
                p.role() == Person.Role.AI ? null : avatars.version(p.id()),
                grants(p).stream().map(RoleGrant::id).toList(), directory.active(p.id()), directory.directRole(p.id()));
    }

    private GroupView view(Directory.Group g, List<Ticket> open) {
        List<String> members = new ArrayList<>(directory.allMembers(g.name()).stream().map(Person::id).toList());
        boolean ai = directory.ai().groups().contains(g.name());
        long count = open.stream().filter(t -> g.name().equalsIgnoreCase(t.assignmentGroup())).count();
        return new GroupView(g.name(), g.category(), g.description(), members, ai, count, g.manager(), g.roles());
    }

    /**
     * Effective roles and their sources. Sign-in rights come from the person's assigned role; a support group grants
     * Agent to its members, so for agents the group is shown as the source, the way service desk tools show inherited roles.
     */
    /**
     * @param p      the person with their effective role
     * @param direct the role given to them directly
     */
    static List<RoleGrant> grants(Person p, Person.Role direct, List<Directory.Group> all) {
        List<RoleGrant> out = new ArrayList<>();
        if (p.role() == Person.Role.AI) {
            out.add(grant("ai", List.of("System")));
            return out;
        }
        out.add(grant("employee", List.of("Everyone")));
        if (p.role() == Person.Role.AGENT || p.role() == Person.Role.ADMIN) {
            List<String> sources = new ArrayList<>(all.stream()
                    .filter(g -> p.groups().contains(g.name()) && g.roles().contains("agent")).map(g -> "Group: " + g.name()).toList());
            if (direct == Person.Role.AGENT) {
                sources.add("Assigned directly");
            }
            if (p.role() == Person.Role.ADMIN) {
                sources.add("Included in Admin");
            }
            out.add(grant("agent", sources));
        }
        if (p.role() == Person.Role.ADMIN) {
            out.add(grant("admin", List.of("Assigned directly")));
        }
        return out;
    }

    private List<RoleGrant> grants(Person p) {
        return grants(p, directory.directRole(p.id()), directory.groups());
    }

    private long openAssigned(String id) {
        return index.count(new IncidentIndex.Filter(null, Ticket.State.IN_PROGRESS, null, id))
                + index.count(new IncidentIndex.Filter(null, Ticket.State.NEW, null, id));
    }

    // ---- Changes (admins only) ----

    private Person admin() {
        Person me = CurrentUser.get();
        if (me.role() != Person.Role.ADMIN) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,
                    "Only admins can change users and groups.");
        }
        return me;
    }

    @PostMapping("/people")
    public PersonView createPerson(@org.springframework.web.bind.annotation.RequestBody Directory.PersonInput in) {
        admin();
        return view(directory.createPerson(in));
    }

    @org.springframework.web.bind.annotation.PutMapping("/people/{id}")
    public PersonView updatePerson(@PathVariable String id, @org.springframework.web.bind.annotation.RequestBody Directory.PersonInput in) {
        return view(directory.updatePerson(id, in, admin().id()));
    }

    public record Active(boolean active) {}

    /** Deactivated people keep their history but can't sign in, and aren't assigned tickets. */
    @PostMapping("/people/{id}/active")
    public PersonView setActive(@PathVariable String id, @org.springframework.web.bind.annotation.RequestBody Active req) {
        return view(directory.setActive(id, req.active(), admin().id()));
    }

    /** Removes a person. Someone with open tickets assigned must have them reassigned first. */
    @org.springframework.web.bind.annotation.DeleteMapping("/people/{id}")
    public Map<String, Boolean> deletePerson(@PathVariable String id) {
        Person me = admin();
        long open = openAssigned(id);
        if (open > 0) {
            throw new IllegalArgumentException("Reassign their " + open + " open ticket" + (open == 1 ? "" : "s") + " first.");
        }
        directory.deletePerson(id, me.id());
        avatars.delete(id);
        pins.delete(id);
        return Map.of("deleted", true);
    }

    @PostMapping("/groups")
    public GroupView createGroup(@org.springframework.web.bind.annotation.RequestBody Directory.GroupInput in) {
        admin();
        return view(directory.createGroup(in), List.of());
    }

    @org.springframework.web.bind.annotation.PutMapping("/groups/{name}")
    public GroupView updateGroup(@PathVariable String name, @org.springframework.web.bind.annotation.RequestBody Directory.GroupInput in) {
        admin();
        return view(directory.updateGroup(name, in), index.all().stream().filter(t -> !t.state().done()).toList());
    }

    /** A group routing sends tickets to, or one with open tickets, can't be deleted. */
    @org.springframework.web.bind.annotation.DeleteMapping("/groups/{name}")
    public Map<String, Boolean> deleteGroup(@PathVariable String name) {
        admin();
        Directory.Group g = directory.groups().stream().filter(x -> x.name().equalsIgnoreCase(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No such group: " + name));
        if (com.resolvedesk.agent.Routing.TARGETS.contains(g.name())) {
            throw new IllegalArgumentException(g.name() + " receives tickets from routing, so it can't be deleted.");
        }
        long open = index.all().stream().filter(t -> !t.state().done() && g.name().equalsIgnoreCase(t.assignmentGroup())).count();
        if (open > 0) {
            throw new IllegalArgumentException(g.name() + " has " + open + " open ticket" + (open == 1 ? "" : "s")
                    + ". Reassign " + (open == 1 ? "it" : "them") + " first.");
        }
        directory.deleteGroup(g.name());
        return Map.of("deleted", true);
    }

    @PostMapping("/groups/{name}/members/{id}")
    public PersonView addMember(@PathVariable String name, @PathVariable String id) {
        admin();
        return view(directory.addMember(name, id));
    }

    @org.springframework.web.bind.annotation.DeleteMapping("/groups/{name}/members/{id}")
    public PersonView removeMember(@PathVariable String name, @PathVariable String id) {
        admin();
        return view(directory.removeMember(name, id));
    }

    private static RoleGrant grant(String id, List<String> sources) {
        Directory.RoleInfo r = Directory.ROLES.stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow();
        return new RoleGrant(r.id(), r.name(), r.description(), sources);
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
