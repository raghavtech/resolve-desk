package com.resolvedesk.call;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Phone PINs, kept apart from the directory so they never travel with an account view. Only a salted PBKDF2 hash is
 * stored. Wrong PINs in a row lock phone verification for that employee for a while.
 */
@Component
public class PinStore {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int ITERATIONS = 210_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    public static class Entry {
        public String hash;
        public String salt;
        public Instant setAt;
        public int failures;
        public Instant lockedUntil;
    }

    public record Status(boolean set, Instant setAt, Instant lockedUntil) {}

    public enum Result {
        OK,
        WRONG,
        /** This wrong PIN reached the limit, so verification is now locked. */
        NOW_LOCKED,
        /** Locked already; the PIN wasn't checked. */
        LOCKED,
        /** No such employee, or no PIN set. Treated like a wrong PIN by callers, so it reveals nothing. */
        NO_PIN
    }

    private final Path file;
    private final SettingsService settings;
    private final Map<String, Entry> pins;
    private Supplier<Instant> clock = Instant::now;

    public PinStore(SettingsService settings) throws IOException {
        this.settings = settings;
        this.file = settings.dataDir().resolve("phone-pins.json");
        this.pins = Files.exists(file)
                ? new LinkedHashMap<>(JSON.readValue(file.toFile(), new TypeReference<Map<String, Entry>>() {}))
                : new LinkedHashMap<>();
    }

    void setClock(Supplier<Instant> clock) {
        this.clock = clock;
    }

    /** Sets or replaces the PIN, and clears any lock. Weak PINs are refused. */
    public synchronized Status set(String personId, String pin) {
        check(personId, pin);
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        Entry e = new Entry();
        e.salt = Base64.getEncoder().encodeToString(salt);
        e.hash = hash(pin, salt);
        e.setAt = clock.get();
        pins.put(personId, e);
        save();
        return status(personId);
    }

    /** Forgets a person's PIN, for when they're removed from the directory. */
    public synchronized void delete(String personId) {
        if (pins.remove(personId) != null) {
            save();
        }
    }

    public synchronized Status status(String personId) {
        Entry e = pins.get(personId);
        return e == null ? new Status(false, null, null)
                : new Status(true, e.setAt, e.lockedUntil != null && e.lockedUntil.isAfter(clock.get()) ? e.lockedUntil : null);
    }

    public synchronized Result verify(String personId, String pin) {
        Entry e = personId == null ? null : pins.get(personId);
        if (e == null) {
            return Result.NO_PIN;
        }
        Instant now = clock.get();
        if (e.lockedUntil != null && e.lockedUntil.isAfter(now)) {
            return Result.LOCKED;
        }
        boolean ok = pin != null && MessageDigest.isEqual(hash(pin, Base64.getDecoder().decode(e.salt)).getBytes(),
                e.hash.getBytes());
        AppSettings.Phone cfg = settings.get().phone;
        if (ok) {
            e.failures = 0;
            e.lockedUntil = null;
            save();
            return Result.OK;
        }
        e.failures++;
        Result r = Result.WRONG;
        if (e.failures >= cfg.maxPinFailures) {
            e.failures = 0;
            e.lockedUntil = now.plus(Duration.ofMinutes(cfg.lockMinutes));
            r = Result.NOW_LOCKED;
        }
        save();
        return r;
    }

    /** 4 to 6 digits, not one digit repeated, not a run like 1234 or 9876, not taken from the employee ID. */
    static void check(String personId, String pin) {
        if (pin == null || !pin.matches("\\d{4,6}")) {
            throw new IllegalArgumentException("A PIN is 4 to 6 digits.");
        }
        if (pin.chars().distinct().count() == 1) {
            throw new IllegalArgumentException("A PIN can't be one digit repeated.");
        }
        boolean up = true, down = true;
        for (int i = 1; i < pin.length(); i++) {
            up &= pin.charAt(i) - pin.charAt(i - 1) == 1;
            down &= pin.charAt(i) - pin.charAt(i - 1) == -1;
        }
        if (up || down) {
            throw new IllegalArgumentException("A PIN can't be a run of digits like 1234.");
        }
        String idDigits = personId == null ? "" : personId.replaceAll("\\D", "");
        if (!idDigits.isEmpty() && (idDigits.contains(pin) || pin.contains(idDigits))) {
            throw new IllegalArgumentException("A PIN can't use the digits of your employee ID.");
        }
    }

    private static String hash(String pin, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, 256);
            return Base64.getEncoder().encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded());
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void save() {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, JSON.writeValueAsString(pins));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
