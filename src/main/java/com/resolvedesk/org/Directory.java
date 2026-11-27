package com.resolvedesk.org;

import com.resolvedesk.config.SettingsService;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * A simulated company directory: the org structure, and each person's Acme network account (the one that signs in
 * to laptops and email). The network account is what the AI specialist can unlock or send a reset link for. It is
 * separate from the service desk portal login, so someone locked out of the network can still file a ticket.
 *
 * <p>Account state, the simulated inbox and reset links are saved to {@code org/state.json} in the data directory.
 */
@Component
public class Directory {
    public static final String AI_ID = "AI0001";
    /** Failed sign-ins before the network account locks, like a typical Active Directory policy. */
    public static final int LOCKOUT_THRESHOLD = 5;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String company;
    private final String domain;
    private final List<Department> departments = new ArrayList<>();
    private final List<Group> groups = new ArrayList<>();
    /** Everyone with their effective role, which sign-in and permissions use. */
    private final Map<String, Person> people = new LinkedHashMap<>();
    /** Everyone with the role given to them directly, as saved. */
    private final Map<String, Person> direct = new LinkedHashMap<>();
    private final java.util.Set<String> inactive = new java.util.HashSet<>();
    private final Path orgFile;
    private final Path stateFile;
    private State state;
    private Supplier<Instant> clock = Instant::now;

    public record Department(String id, String name, String head) {}

    /**
     * An assignment group.
     *
     * @param manager the person who leads it, by id
     * @param roles   roles its members get by belonging to it, such as "agent"
     */
    public record Group(String name, String category, String description, String manager, List<String> roles) {}

    /** A role the app enforces, for showing what each one allows. */
    public record RoleInfo(String id, String name, String description) {}

    public static final List<RoleInfo> ROLES = List.of(
            new RoleInfo("employee", "Employee", "Files tickets, calls IT, and sees their own tickets and inbox."),
            new RoleInfo("agent", "Agent", "Works tickets for their groups, sees work notes, and approves the AI specialist's actions."),
            new RoleInfo("admin", "Admin", "Changes settings, imports data, and manages the AI specialist, voice assistant and privacy. Includes Agent."),
            new RoleInfo("ai", "AI specialist", "The AI specialist's own role: the first assignee in every group."));

    /** A simulated network account. Passwords are never stored: only when one was last set. */
    public static class Account {
        public boolean enabled = true;
        public boolean locked;
        public int failedAttempts;
        public Instant lockedAt;
        public Instant passwordLastSet;
        public Instant unlockedAt;
        public String unlockedBy;
    }

    /** A message in the simulated email inbox. */
    public static class Message {
        public String id;
        public String to;
        public String from;
        public String subject;
        public String body;
        public Instant at;
        /** A password reset token the message links to, or null. */
        public String resetToken;
        public String ticket;
        /** When the recipient opened it, or null while unread. */
        public Instant readAt;
    }

    public static class ResetLink {
        public String token;
        public String personId;
        public Instant createdAt;
        public Instant expiresAt;
        public Instant usedAt;
        public String ticket;
    }

    public static class State {
        public Map<String, Account> accounts = new LinkedHashMap<>();
        public List<Message> messages = new ArrayList<>();
        public List<ResetLink> resetLinks = new ArrayList<>();
    }

    public Directory(SettingsService settings) throws IOException {
        // The bundled org seeds an editable copy in the data folder; from then on the copy is what's read and saved.
        orgFile = settings.dataDir().resolve("org").resolve("directory.json");
        Files.createDirectories(orgFile.getParent());
        boolean seeded = Files.exists(orgFile);
        JsonNode root;
        if (seeded) {
            root = JSON.readTree(orgFile.toFile());
        } else {
            try (InputStream in = new ClassPathResource("org/company.json").getInputStream()) {
                root = JSON.readTree(in);
            }
        }
        company = root.path("company").asString();
        domain = root.path("domain").asString();
        for (JsonNode d : root.path("departments")) {
            departments.add(new Department(d.path("id").asString(), d.path("name").asString(), d.path("head").asString()));
        }
        for (JsonNode g : root.path("groups")) {
            List<String> roles = new ArrayList<>();
            g.path("roles").forEach(r -> roles.add(r.asString()));
            groups.add(new Group(g.path("name").asString(), g.path("category").asString(), g.path("description").asString(),
                    g.path("manager").isMissingNode() ? null : g.path("manager").asString(),
                    roles.isEmpty() ? List.of("agent") : List.copyOf(roles)));
        }
        for (JsonNode p : root.path("people")) {
            List<String> gs = new ArrayList<>();
            p.path("groups").forEach(g -> gs.add(g.asString()));
            String name = p.path("name").asString();
            String username = p.path("username").isMissingNode()
                    ? name.toLowerCase(Locale.ROOT).replaceAll("[^a-z ]", "").trim().replace(' ', '.') : p.path("username").asString();
            Person.Role role = Person.Role.valueOf(p.path("role").asString());
            if (!seeded && role == Person.Role.AGENT && gs.stream().anyMatch(g -> groups.stream()
                    .anyMatch(x -> x.name().equals(g) && x.roles().contains("agent")))) {
                // Seeding: an agent in a support group gets Agent from the group, the way service desk tools model it.
                role = Person.Role.EMPLOYEE;
            }
            String id = p.path("id").asString();
            direct.put(id, new Person(id, name, p.path("title").asString(),
                    p.path("department").asString(), p.path("location").asString(), role,
                    p.path("manager").isMissingNode() ? null : p.path("manager").asString(), List.copyOf(gs),
                    role == Person.Role.AI ? "ai.specialist" : username,
                    p.path("email").isMissingNode() ? username + "@" + domain : p.path("email").asString()));
            if (!p.path("active").asBoolean(true)) {
                inactive.add(id);
            }
        }
        refresh();
        if (!seeded) {
            saveOrg();
        }
        stateFile = settings.dataDir().resolve("org").resolve("state.json");
        Files.createDirectories(stateFile.getParent());
        state = Files.exists(stateFile) ? JSON.readValue(stateFile.toFile(), State.class) : new State();
    }

    void setClock(Supplier<Instant> clock) {
        this.clock = clock;
    }

    public String company() {
        return company;
    }

    public String domain() {
        return domain;
    }

    public List<Department> departments() {
        return List.copyOf(departments);
    }

    public synchronized List<Group> groups() {
        return List.copyOf(groups);
    }

    /** Everyone, deactivated people included. */
    public synchronized List<Person> people() {
        return List.copyOf(people.values());
    }

    public synchronized Person get(String id) {
        return id == null ? null : people.get(id);
    }

    /** Only active people can sign in. */
    public synchronized Person byUsername(String username) {
        String u = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        return people.values().stream().filter(p -> !inactive.contains(p.id()))
                .filter(p -> p.username().equals(u) || p.email().equals(u)).findFirst().orElse(null);
    }

    public synchronized Person ai() {
        return people.get(AI_ID);
    }

    /** Support staff who work a group's queue, excluding the AI specialist. */
    public synchronized List<Person> members(String group) {
        return people.values().stream()
                .filter(p -> p.role() == Person.Role.AGENT || p.role() == Person.Role.ADMIN)
                .filter(p -> !inactive.contains(p.id()))
                .filter(p -> p.groups().contains(group)).toList();
    }

    /** Everyone in a group as the directory shows it: active and inactive, employees included, not the AI. */
    public synchronized List<Person> allMembers(String group) {
        return people.values().stream().filter(p -> p.role() != Person.Role.AI && p.groups().contains(group)).toList();
    }

    // ---- Editing the directory (admins). Saved to org/directory.json in the data folder. ----

    /** What an admin enters for a person. On an update, null groups leave memberships as they are. */
    public record PersonInput(String name, String title, String department, String location, Person.Role role,
                              String manager, List<String> groups) {}

    /** What an admin enters for a group. The name can't change once created: tickets refer to groups by name. */
    public record GroupInput(String name, String category, String description, String manager, List<String> roles,
                             Boolean includeAi) {}

    /** Roles a group may grant its members. */
    public static final java.util.Set<String> GROUP_ROLES = java.util.Set.of("agent");

    public synchronized boolean active(String id) {
        return id != null && people.containsKey(id) && !inactive.contains(id);
    }

    /** The role given to the person themselves, before what their groups add. */
    public synchronized Person.Role directRole(String id) {
        Person p = direct.get(id);
        return p == null ? null : p.role();
    }

    public synchronized Person createPerson(PersonInput in) {
        String name = text(in.name(), "Name", 80);
        Person.Role role = in.role() == null ? Person.Role.EMPLOYEE : in.role();
        if (role == Person.Role.AI) {
            throw new IllegalArgumentException("There's only one AI specialist.");
        }
        String id = "E" + (direct.keySet().stream().filter(k -> k.matches("E\\d+")).mapToInt(k -> Integer.parseInt(k.substring(1)))
                .max().orElse(1000) + 1);
        String base = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z ]", "").trim().replaceAll("\\s+", ".");
        if (base.isEmpty()) {
            throw new IllegalArgumentException("The name needs some letters, for the username.");
        }
        String username = base;
        for (int i = 2; usernameTaken(username); i++) {
            username = base + i;
        }
        List<String> groupsIn = in.groups() == null ? List.of() : in.groups().stream().distinct().toList();
        groupsIn.forEach(this::requireGroup);
        Person p = new Person(id, name, text(in.title(), "Title", 80), department(in.department()),
                text(in.location(), "Location", 60), role, manager(in.manager(), id), List.copyOf(groupsIn),
                username, username + "@" + domain);
        direct.put(id, p);
        refreshAndSave();
        return people.get(id);
    }

    public synchronized Person updatePerson(String id, PersonInput in, String actorId) {
        Person old = requireEditable(id);
        Person.Role role = in.role() == null ? old.role() : in.role();
        if (role == Person.Role.AI) {
            throw new IllegalArgumentException("There's only one AI specialist.");
        }
        List<String> groupsIn = in.groups() == null ? old.groups() : in.groups().stream().distinct().toList();
        groupsIn.forEach(this::requireGroup);
        // Usernames and emails stay as they were, so sign-in and mail keep working after a name change.
        Person next = new Person(id, text(in.name(), "Name", 80), text(in.title(), "Title", 80), department(in.department()),
                text(in.location(), "Location", 60), role, manager(in.manager(), id), List.copyOf(groupsIn), old.username(), old.email());
        apply(() -> direct.put(id, next), () -> direct.put(id, old), "That would leave no active admin.");
        return people.get(id);
    }

    public synchronized Person setActive(String id, boolean active, String actorId) {
        requireEditable(id);
        if (!active && id.equals(actorId)) {
            throw new IllegalArgumentException("You can't deactivate yourself.");
        }
        apply(() -> {
            if (active) {
                inactive.remove(id);
            } else {
                inactive.add(id);
            }
        }, () -> {
            if (active) {
                inactive.add(id);
            } else {
                inactive.remove(id);
            }
        }, "That would leave no active admin.");
        return people.get(id);
    }

    /**
     * Removes a person. Their tickets keep the name they were filed under. People who reported to them now report to
     * their manager.
     */
    public synchronized void deletePerson(String id, String actorId) {
        Person p = requireEditable(id);
        if (id.equals(actorId)) {
            throw new IllegalArgumentException("You can't delete yourself.");
        }
        List<String> managed = groups.stream().filter(g -> id.equals(g.manager())).map(Group::name).toList();
        if (!managed.isEmpty()) {
            throw new IllegalArgumentException(p.name() + " manages " + String.join(", ", managed)
                    + ". Choose another manager for " + (managed.size() == 1 ? "it" : "them") + " first.");
        }
        Map<String, Person> before = new LinkedHashMap<>(direct);
        apply(() -> {
            direct.remove(id);
            for (Person r : List.copyOf(direct.values())) {
                if (id.equals(r.manager())) {
                    direct.put(r.id(), withManager(r, p.manager()));
                }
            }
        }, () -> {
            direct.clear();
            direct.putAll(before);
        }, "That would leave no active admin.");
        inactive.remove(id);
        state.accounts.remove(id);
        save();
    }

    public synchronized Group createGroup(GroupInput in) {
        String name = text(in.name(), "Name", 60);
        if (groups.stream().anyMatch(g -> g.name().equalsIgnoreCase(name))) {
            throw new IllegalArgumentException("There's already a group called " + name + ".");
        }
        Group g = new Group(name, category(in.category()), text(in.description(), "Description", 300),
                groupManager(in.manager()), roles(in.roles()));
        groups.add(g);
        if (in.includeAi() == null || in.includeAi()) {
            Person ai = direct.get(AI_ID);
            List<String> gs = new ArrayList<>(ai.groups());
            gs.add(name);
            direct.put(AI_ID, withGroups(ai, gs));
        }
        refreshAndSave();
        return g;
    }

    public synchronized Group updateGroup(String name, GroupInput in) {
        Group old = requireGroup(name);
        Group next = new Group(old.name(), category(in.category()), text(in.description(), "Description", 300),
                groupManager(in.manager()), roles(in.roles()));
        int at = groups.indexOf(old);
        Person ai = direct.get(AI_ID);
        apply(() -> {
            groups.set(at, next);
            if (in.includeAi() != null) {
                List<String> gs = new ArrayList<>(ai.groups());
                gs.remove(old.name());
                if (in.includeAi()) {
                    gs.add(old.name());
                }
                direct.put(AI_ID, withGroups(ai, gs));
            }
        }, () -> {
            groups.set(at, old);
            direct.put(AI_ID, ai);
        }, "That would leave no active admin.");
        return next;
    }

    /** Removes a group and everyone's membership in it. Callers check it has no open tickets and isn't routed to. */
    public synchronized void deleteGroup(String name) {
        Group g = requireGroup(name);
        Map<String, Person> before = new LinkedHashMap<>(direct);
        List<Group> groupsBefore = new ArrayList<>(groups);
        apply(() -> {
            groups.remove(g);
            for (Person p : List.copyOf(direct.values())) {
                if (p.groups().contains(g.name())) {
                    List<String> gs = new ArrayList<>(p.groups());
                    gs.remove(g.name());
                    direct.put(p.id(), withGroups(p, gs));
                }
            }
        }, () -> {
            groups.clear();
            groups.addAll(groupsBefore);
            direct.clear();
            direct.putAll(before);
        }, "That would leave no active admin.");
    }

    public synchronized Person addMember(String group, String personId) {
        Group g = requireGroup(group);
        Person p = requireEditable(personId);
        if (!p.groups().contains(g.name())) {
            List<String> gs = new ArrayList<>(p.groups());
            gs.add(g.name());
            direct.put(personId, withGroups(p, gs));
            refreshAndSave();
        }
        return people.get(personId);
    }

    public synchronized Person removeMember(String group, String personId) {
        Group g = requireGroup(group);
        Person p = requireEditable(personId);
        if (p.groups().contains(g.name())) {
            List<String> gs = new ArrayList<>(p.groups());
            gs.remove(g.name());
            apply(() -> direct.put(personId, withGroups(p, gs)), () -> direct.put(personId, p),
                    "That would leave no active admin.");
        }
        return people.get(personId);
    }

    /** Makes a change, then undoes it if it would leave nobody able to administer the app. */
    private void apply(Runnable change, Runnable undo, String why) {
        change.run();
        refresh();
        boolean admin = people.values().stream().anyMatch(p -> p.role() == Person.Role.ADMIN && !inactive.contains(p.id()));
        if (!admin) {
            undo.run();
            refresh();
            throw new IllegalArgumentException(why);
        }
        saveOrg();
    }

    private void refreshAndSave() {
        refresh();
        saveOrg();
    }

    /** Effective roles: the role given directly, raised to Agent by membership of a group that grants it. */
    private void refresh() {
        people.clear();
        java.util.Set<String> granting = new java.util.HashSet<>();
        groups.stream().filter(g -> g.roles().contains("agent")).forEach(g -> granting.add(g.name()));
        for (Person p : direct.values()) {
            Person.Role r = p.role();
            if (r == Person.Role.EMPLOYEE && p.groups().stream().anyMatch(granting::contains)) {
                r = Person.Role.AGENT;
            }
            people.put(p.id(), new Person(p.id(), p.name(), p.title(), p.department(), p.location(), r, p.manager(),
                    p.groups(), p.username(), p.email()));
        }
    }

    private void saveOrg() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("company", company);
        out.put("domain", domain);
        out.put("departments", departments);
        out.put("groups", groups);
        List<Map<String, Object>> ps = new ArrayList<>();
        for (Person p : direct.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            m.put("name", p.name());
            m.put("title", p.title());
            m.put("department", p.department());
            m.put("location", p.location());
            m.put("role", p.role().name());
            if (p.manager() != null) {
                m.put("manager", p.manager());
            }
            m.put("groups", p.groups());
            m.put("username", p.username());
            m.put("email", p.email());
            if (inactive.contains(p.id())) {
                m.put("active", false);
            }
            ps.add(m);
        }
        out.put("people", ps);
        Path tmp = orgFile.resolveSibling("directory.json.tmp");
        try {
            Files.writeString(tmp, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(out));
            Files.move(tmp, orgFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save the directory", e);
        }
    }

    private boolean usernameTaken(String u) {
        return direct.values().stream().anyMatch(p -> p.username().equals(u));
    }

    private Person requireEditable(String id) {
        Person p = id == null ? null : direct.get(id);
        if (p == null || p.role() == Person.Role.AI) {
            throw new IllegalArgumentException(p == null ? "No such person." : "The AI specialist can't be changed here.");
        }
        return p;
    }

    private Group requireGroup(String name) {
        return groups.stream().filter(g -> g.name().equalsIgnoreCase(name == null ? "" : name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No such group: " + name));
    }

    private static String text(String v, String what, int max) {
        String t = v == null ? "" : v.strip();
        if (t.isEmpty()) {
            throw new IllegalArgumentException(what + " is required.");
        }
        if (t.length() > max) {
            throw new IllegalArgumentException(what + " can be at most " + max + " characters.");
        }
        return t;
    }

    private String department(String id) {
        return departments.stream().filter(d -> d.id().equalsIgnoreCase(id == null ? "" : id)).map(Department::id).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Choose a department."));
    }

    private String manager(String id, String self) {
        if (id == null || id.isBlank()) {
            return null;
        }
        if (id.equals(self)) {
            throw new IllegalArgumentException("Someone can't be their own manager.");
        }
        Person m = direct.get(id);
        if (m == null || m.role() == Person.Role.AI) {
            throw new IllegalArgumentException("No such manager.");
        }
        // No loops: walking up from the manager must not reach this person.
        for (String up = m.manager(); up != null; up = direct.containsKey(up) ? direct.get(up).manager() : null) {
            if (up.equals(self)) {
                throw new IllegalArgumentException("That manager reports to this person, which would make a loop.");
            }
        }
        return id;
    }

    private String groupManager(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        Person m = direct.get(id);
        if (m == null || m.role() == Person.Role.AI || inactive.contains(id)) {
            throw new IllegalArgumentException("Choose an active person as the group's manager.");
        }
        return id;
    }

    private static String category(String c) {
        String v = c == null ? "" : c.strip().toUpperCase(Locale.ROOT);
        if (!List.of("IT", "HR", "CSM").contains(v)) {
            throw new IllegalArgumentException("Choose a type: IT, HR or customer service.");
        }
        return v;
    }

    private static List<String> roles(List<String> in) {
        List<String> out = in == null ? List.of() : in.stream().map(r -> r.strip().toLowerCase(Locale.ROOT)).distinct().toList();
        for (String r : out) {
            if (!GROUP_ROLES.contains(r)) {
                throw new IllegalArgumentException("A group can grant only these roles: " + String.join(", ", GROUP_ROLES) + ".");
            }
        }
        return out;
    }

    private static Person withGroups(Person p, List<String> gs) {
        return new Person(p.id(), p.name(), p.title(), p.department(), p.location(), p.role(), p.manager(), List.copyOf(gs),
                p.username(), p.email());
    }

    private static Person withManager(Person p, String manager) {
        return new Person(p.id(), p.name(), p.title(), p.department(), p.location(), p.role(), manager, p.groups(),
                p.username(), p.email());
    }

    // ---- Network accounts ----

    /** A copy of the account, so callers can't change it without going through this class. */
    public synchronized Account account(String personId) {
        requirePerson(personId);
        return copy(state.accounts.computeIfAbsent(personId, k -> new Account()));
    }

    /** Simulates failed sign-ins on the network account. Enough of them lock it. */
    public synchronized Account failSignIns(String personId, int attempts) {
        requirePerson(personId);
        Account a = state.accounts.computeIfAbsent(personId, k -> new Account());
        a.failedAttempts += Math.max(1, attempts);
        if (a.failedAttempts >= LOCKOUT_THRESHOLD && !a.locked) {
            a.locked = true;
            a.lockedAt = clock.get();
        }
        save();
        return copy(a);
    }

    /** Unlocks the network account. Returns false if it wasn't locked. */
    public synchronized boolean unlock(String personId, String by) {
        requirePerson(personId);
        Account a = state.accounts.computeIfAbsent(personId, k -> new Account());
        if (!a.locked) {
            return false;
        }
        a.locked = false;
        a.failedAttempts = 0;
        a.unlockedAt = clock.get();
        a.unlockedBy = by;
        save();
        return true;
    }

    public synchronized void setEnabled(String personId, boolean enabled) {
        requirePerson(personId);
        state.accounts.computeIfAbsent(personId, k -> new Account()).enabled = enabled;
        save();
    }

    /** Reset links sent to this person since the given time, for rate limiting. */
    public synchronized long resetLinksSince(String personId, Instant since) {
        return state.resetLinks.stream().filter(r -> r.personId.equals(personId) && r.createdAt.isAfter(since)).count();
    }

    /**
     * Creates a reset link and emails it to the person's registered work address. The address always comes from the
     * directory, never from the ticket, so a ticket can't redirect a reset link to someone else.
     */
    public synchronized ResetLink sendResetLink(String personId, Duration validFor, String ticket) {
        Person p = requirePerson(personId);
        ResetLink r = new ResetLink();
        byte[] raw = new byte[24];
        RANDOM.nextBytes(raw);
        r.token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        r.personId = personId;
        r.createdAt = clock.get();
        r.expiresAt = r.createdAt.plus(validFor);
        r.ticket = ticket;
        state.resetLinks.add(r);
        Message m = message(personId, "Acme IT <it-noreply@" + domain + ">", "Reset your Acme network password",
                "Hi " + p.firstName() + ",\n\nUse the link below to set a new password for your Acme network account. "
                        + "Setting a new password also unlocks the account.\n\nThe link works once and expires in "
                        + validFor.toMinutes() + " minutes. If you didn't ask for this, tell the service desk.",
                ticket);
        m.resetToken = r.token;
        save();
        return copyLink(r);
    }

    public synchronized boolean resetLinkActive(String token) {
        return state.resetLinks.stream().anyMatch(r -> r.token.equals(token) && r.usedAt == null && clock.get().isBefore(r.expiresAt));
    }

    public synchronized ResetLink resetLink(String token) {
        return state.resetLinks.stream().filter(r -> r.token.equals(token)).findFirst().map(Directory::copyLink).orElse(null);
    }

    /**
     * Completes a reset: the link must belong to the signed-in person, be unused and unexpired. The new password is
     * checked against a simple policy and then discarded, since this directory is simulated.
     */
    public synchronized Account completeReset(String token, String personId, String newPassword) {
        ResetLink r = state.resetLinks.stream().filter(x -> x.token.equals(token)).findFirst().orElse(null);
        if (r == null || !r.personId.equals(personId)) {
            throw new IllegalArgumentException("This reset link isn't valid for your account.");
        }
        if (r.usedAt != null) {
            throw new IllegalArgumentException("This reset link was already used. Ask for a new one.");
        }
        if (clock.get().isAfter(r.expiresAt)) {
            throw new IllegalArgumentException("This reset link has expired. Ask for a new one.");
        }
        String problem = passwordProblem(newPassword);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        r.usedAt = clock.get();
        Account a = state.accounts.computeIfAbsent(personId, k -> new Account());
        a.passwordLastSet = r.usedAt;
        if (a.locked) {
            a.locked = false;
            a.unlockedAt = r.usedAt;
            a.unlockedBy = "password reset";
        }
        a.failedAttempts = 0;
        save();
        return copy(a);
    }

    static String passwordProblem(String pw) {
        if (pw == null || pw.length() < 12) {
            return "Use at least 12 characters.";
        }
        if (!pw.matches(".*[A-Za-z].*") || !pw.matches(".*\\d.*")) {
            return "Use both letters and numbers.";
        }
        return null;
    }

    // ---- Simulated email ----

    public synchronized Message send(String to, String subject, String body, String ticket) {
        Message m = message(to, "Acme Service Desk <servicedesk@" + domain + ">", subject, body, ticket);
        save();
        return copyMessage(m);
    }

    /** Newest first. A null recipient means everyone's messages, for support staff. */
    public synchronized List<Message> inbox(String personId, int limit) {
        return state.messages.stream().filter(m -> personId == null || m.to.equals(personId))
                .sorted(Comparator.comparing((Message m) -> m.at).reversed()).limit(limit).map(Directory::copyMessage).toList();
    }

    /** Marks one of the person's own messages as read. Someone else's message is treated as not found. */
    public synchronized Message markRead(String personId, String messageId) {
        Message m = state.messages.stream().filter(x -> x.id.equals(messageId) && x.to.equals(personId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No such message."));
        if (m.readAt == null) {
            m.readAt = Instant.now();
            save();
        }
        return copyMessage(m);
    }

    public synchronized long unread(String personId) {
        return state.messages.stream().filter(m -> m.to.equals(personId) && m.readAt == null).count();
    }

    /** Clears accounts, messages and reset links: the demo's starting state. */
    public synchronized void reset() {
        state = new State();
        save();
    }

    private Message message(String to, String from, String subject, String body, String ticket) {
        Message m = new Message();
        m.id = Long.toString(clock.get().toEpochMilli(), 36) + Integer.toString(RANDOM.nextInt(1 << 20), 36);
        m.to = to;
        m.from = from;
        m.subject = subject;
        m.body = body;
        m.at = clock.get();
        m.ticket = ticket;
        state.messages.add(m);
        // Keep the file small: a demo doesn't need more than the latest few hundred messages.
        if (state.messages.size() > 500) {
            state.messages.subList(0, state.messages.size() - 500).clear();
        }
        return m;
    }

    private Person requirePerson(String id) {
        Person p = get(id);
        if (p == null || p.role() == Person.Role.AI) {
            throw new IllegalArgumentException("No such person: " + id);
        }
        return p;
    }

    private void save() {
        Path tmp = stateFile.resolveSibling("state.json.tmp");
        try {
            Files.writeString(tmp, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(state));
            Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save directory state", e);
        }
    }

    private static Account copy(Account a) {
        Account c = new Account();
        c.enabled = a.enabled;
        c.locked = a.locked;
        c.failedAttempts = a.failedAttempts;
        c.lockedAt = a.lockedAt;
        c.passwordLastSet = a.passwordLastSet;
        c.unlockedAt = a.unlockedAt;
        c.unlockedBy = a.unlockedBy;
        return c;
    }

    private static ResetLink copyLink(ResetLink r) {
        ResetLink c = new ResetLink();
        c.token = r.token;
        c.personId = r.personId;
        c.createdAt = r.createdAt;
        c.expiresAt = r.expiresAt;
        c.usedAt = r.usedAt;
        c.ticket = r.ticket;
        return c;
    }

    private static Message copyMessage(Message m) {
        Message c = new Message();
        c.id = m.id;
        c.to = m.to;
        c.from = m.from;
        c.subject = m.subject;
        c.body = m.body;
        c.at = m.at;
        c.resetToken = m.resetToken;
        c.ticket = m.ticket;
        c.readAt = m.readAt;
        return c;
    }
}
