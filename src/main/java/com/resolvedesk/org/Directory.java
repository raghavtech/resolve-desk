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
    private final Map<String, Person> people = new LinkedHashMap<>();
    private final Path stateFile;
    private State state;
    private Supplier<Instant> clock = Instant::now;

    public record Department(String id, String name, String head) {}

    public record Group(String name, String category, String description) {}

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
        JsonNode root;
        try (InputStream in = new ClassPathResource("org/company.json").getInputStream()) {
            root = JSON.readTree(in);
        }
        company = root.path("company").asString();
        domain = root.path("domain").asString();
        for (JsonNode d : root.path("departments")) {
            departments.add(new Department(d.path("id").asString(), d.path("name").asString(), d.path("head").asString()));
        }
        for (JsonNode g : root.path("groups")) {
            groups.add(new Group(g.path("name").asString(), g.path("category").asString(), g.path("description").asString()));
        }
        for (JsonNode p : root.path("people")) {
            List<String> gs = new ArrayList<>();
            p.path("groups").forEach(g -> gs.add(g.asString()));
            String name = p.path("name").asString();
            String username = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z ]", "").trim().replace(' ', '.');
            Person.Role role = Person.Role.valueOf(p.path("role").asString());
            people.put(p.path("id").asString(), new Person(p.path("id").asString(), name, p.path("title").asString(),
                    p.path("department").asString(), p.path("location").asString(), role,
                    p.path("manager").isMissingNode() ? null : p.path("manager").asString(), List.copyOf(gs),
                    role == Person.Role.AI ? "ai.specialist" : username, username + "@" + domain));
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

    public List<Group> groups() {
        return List.copyOf(groups);
    }

    public List<Person> people() {
        return List.copyOf(people.values());
    }

    public Person get(String id) {
        return id == null ? null : people.get(id);
    }

    public Person byUsername(String username) {
        String u = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        return people.values().stream().filter(p -> p.username().equals(u) || p.email().equals(u)).findFirst().orElse(null);
    }

    public Person ai() {
        return people.get(AI_ID);
    }

    /** Support staff who work a group's queue, excluding the AI specialist. */
    public List<Person> members(String group) {
        return people.values().stream()
                .filter(p -> p.role() == Person.Role.AGENT || p.role() == Person.Role.ADMIN)
                .filter(p -> p.groups().contains(group)).toList();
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
