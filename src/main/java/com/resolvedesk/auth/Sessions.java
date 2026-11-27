package com.resolvedesk.auth;

import com.resolvedesk.org.Directory;
import com.resolvedesk.org.Person;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Basic sign-in for the demo: every person shares one configurable password, and sessions live in memory, so a
 * restart signs everyone out. The password is compared as a PBKDF2 hash in constant time, and repeated failures for
 * a username slow down further attempts.
 */
@Component
public class Sessions {
    public static final String COOKIE = "RS_SESSION";
    static final Duration IDLE = Duration.ofHours(12);
    private static final int MAX_FAILURES = 5;
    private static final Duration COOLDOWN = Duration.ofMinutes(1);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Directory directory;
    private final byte[] salt = new byte[16];
    private final byte[] expected;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Failures> failures = new ConcurrentHashMap<>();

    record Session(String personId, Instant expires) {}

    record Failures(int count, Instant until) {}

    public static class LoginException extends RuntimeException {
        public LoginException(String message) {
            super(message);
        }
    }

    public Sessions(Directory directory, @Value("${resolvedesk.demo-password:acme123}") String password) {
        this.directory = directory;
        RANDOM.nextBytes(salt);
        this.expected = hash(password);
    }

    /** Returns a new session token, or throws with a message safe to show. */
    public String login(String username, String password) {
        String key = username == null ? "" : username.trim().toLowerCase();
        Failures f = failures.get(key);
        if (f != null && f.count() >= MAX_FAILURES && Instant.now().isBefore(f.until())) {
            throw new LoginException("Too many failed attempts. Wait a minute and try again.");
        }
        Person p = directory.byUsername(key);
        // Hash even for an unknown user, so timing doesn't reveal which usernames exist.
        boolean ok = MessageDigest.isEqual(hash(password == null ? "" : password), expected);
        if (p == null || !ok || p.role() == Person.Role.AI) {
            failures.merge(key, new Failures(1, Instant.now().plus(COOLDOWN)),
                    (a, b) -> new Failures(a.count() + 1, Instant.now().plus(COOLDOWN)));
            throw new LoginException("Wrong username or password.");
        }
        failures.remove(key);
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        sessions.put(token, new Session(p.id(), Instant.now().plus(IDLE)));
        return token;
    }

    /** The signed-in person, extending the session, or null. */
    public Person get(String token) {
        if (token == null) {
            return null;
        }
        Session s = sessions.get(token);
        if (s == null) {
            return null;
        }
        if (Instant.now().isAfter(s.expires())) {
            sessions.remove(token);
            return null;
        }
        if (!directory.active(s.personId())) {
            // Deactivated or deleted since signing in: the session ends at once.
            sessions.remove(token);
            return null;
        }
        sessions.put(token, new Session(s.personId(), Instant.now().plus(IDLE)));
        return directory.get(s.personId());
    }

    public void logout(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    private byte[] hash(String password) {
        try {
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return f.generateSecret(new PBEKeySpec(password.toCharArray(), salt, 60_000, 256)).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

}
