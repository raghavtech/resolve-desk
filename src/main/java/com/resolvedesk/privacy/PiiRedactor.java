package com.resolvedesk.privacy;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.org.Directory;
import com.resolvedesk.org.Person;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Finds personal data in ticket and article text and masks it with a placeholder such as {@code [EMAIL]}. Past
 * incidents are shown to other people and sent to the model, so whatever leaves search goes through here. The
 * ticket itself keeps the original text.
 *
 * <p>Detection is rules, not a model. Built-in detectors cover emails, phone numbers, ID, card and bank numbers,
 * salary figures (an amount counts only when its sentence is about pay, so a $500 refund limit stays), and people's
 * names from the company directory, after a title such as "Ms", or after words like "called" or "manager". Admins
 * add their own rules (a pattern, optionally only in sentences with certain words) and an allow-list of values that
 * must never be masked, such as the service desk's own email and phone line.
 */
@Component
public class PiiRedactor {

    /** A built-in detector, with what it masks and an example for the Privacy page. */
    public record BuiltIn(String key, String label, String placeholder, String description, String example) {}

    public static final List<BuiltIn> BUILT_INS = List.of(
            new BuiltIn("emails", "Email addresses", "[EMAIL]", "Any email address.", "jane.doe@example.com"),
            new BuiltIn("phones", "Phone numbers", "[PHONE]",
                    "Numbers with 9 to 15 digits in phone format. Short extensions like ext. 4357 stay.", "+44 20 7946 0958"),
            new BuiltIn("idNumbers", "ID numbers", "[ID NUMBER]",
                    "US Social Security, Indian Aadhaar and PAN, and UK National Insurance numbers.", "078-05-1120"),
            new BuiltIn("employeeIds", "Employee IDs", "[EMPLOYEE ID]",
                    "IDs in the company format below, and any number after \"employee ID\".", "E1042"),
            new BuiltIn("financial", "Card and bank numbers", "[CARD NUMBER] / [BANK ACCOUNT]",
                    "Card numbers that pass the Luhn check, IBANs, and numbers after \"account\", \"routing\", \"sort code\" or \"IFSC\".",
                    "4111 1111 1111 1111"),
            new BuiltIn("salary", "Salary figures", "[SALARY]",
                    "Money amounts in a sentence about pay (salary, bonus, raise, CTC, LPA…). Other amounts stay.", "a base salary of $92,000"),
            new BuiltIn("names", "People's names", "[PERSON]",
                    "Everyone in the company directory, names after Mr/Ms/Dr, and two-word names after words like \"called\", \"manager\" or \"customer\".",
                    "Called Daniel Okafor"));

    public record Finding(String kind, String placeholder, int start, int end, String value) {}

    /** Masked text and how many of each kind were masked. */
    public record Result(String text, Map<String, Integer> counts) {
        public int total() {
            return counts.values().stream().mapToInt(Integer::intValue).sum();
        }
    }

    private static final Pattern EMAIL = Pattern.compile("(?<![\\w.+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+(?![\\w-])");
    // Loose on purpose; the digit count check throws out dates, versions and short codes.
    private static final Pattern PHONE = Pattern.compile("(?<![\\w+/.-])(?:\\+\\d{1,3}[\\s.-]?)?(?:\\(\\d{1,4}\\)[\\s.-]?)?\\d{2,5}(?:[\\s.-]\\d{2,5}){1,4}(?![\\w/-])");
    private static final Pattern SSN = Pattern.compile("(?<![\\d-])\\d{3}-\\d{2}-\\d{4}(?![\\d-])");
    private static final Pattern AADHAAR = Pattern.compile("(?<!\\d)\\d{4} \\d{4} \\d{4}(?! ?\\d)");
    private static final Pattern UK_NI = Pattern.compile("\\b[A-CEGHJ-PR-TW-Z]{2} ?\\d{2} ?\\d{2} ?\\d{2} ?[A-D]\\b");
    private static final Pattern PAN = Pattern.compile("\\b[A-Z]{5}\\d{4}[A-Z]\\b");
    private static final Pattern CARD = Pattern.compile("(?<![\\d-])\\d(?:[ -]?\\d){12,18}(?![\\d-])");
    private static final Pattern IBAN = Pattern.compile("\\b[A-Z]{2}\\d{2}(?: ?[A-Z0-9]{4}){2,7}(?: ?[A-Z0-9]{1,4})?\\b");
    private static final Pattern ACCOUNT = Pattern.compile("(?i)\\b(?:account|acct|routing|sort code|IFSC)(?:\\s+(?:number|no\\.?|#|code))?\\s*[:#]?\\s*([A-Z0-9][A-Z0-9 -]{4,20}\\d)");
    private static final Pattern EMPLOYEE_CONTEXT = Pattern.compile("(?i)\\b(?:employee|emp|staff)\\s*(?:id|number|no\\.?|#)\\s*[:#]?\\s*([A-Z]{0,3}\\d{3,10})\\b");
    private static final Pattern MONEY = Pattern.compile("(?:[$€£₹]\\s?\\d(?:[\\d,]*\\d)?(?:\\.\\d+)?(?:\\s?(?:k|K|m|M|million|lakhs?|LPA|per annum|a year|/year|/yr))?"
            + "|\\b\\d(?:[\\d,]*\\d)?(?:\\.\\d+)?\\s?(?:LPA|lakhs? per annum|USD|EUR|GBP|INR|dollars|euros|pounds|rupees)\\b)");
    private static final Pattern PAY_WORDS = Pattern.compile("(?i)\\b(?:salary|salaries|pay rise|payrise|pay raise|salary raise|a raise|raise of|compensation|bonus|wages?|earns?|earning|ctc|lpa|"
            + "package|annual pay|base pay|per annum|hourly rate|pay grade|stipend|increment|remuneration)\\b");
    private static final Pattern SENTENCE = Pattern.compile("[^.!?\\n]+(?:[.!?](?!\\d)|\\n|$)");
    private static final Pattern TITLED = Pattern.compile("\\b(?:Mr|Mrs|Ms|Miss|Mx|Dr)\\.?\\s+([A-Z][a-z]+(?:[ -][A-Z][a-z]+)?)");
    private static final Pattern CONTEXT_NAME = Pattern.compile("\\b(?:[Cc]alled|[Ee]mailed|[Pp]honed|[Cc]ontacted|[Mm]essaged|[Ss]poke (?:to|with)|"
            + "[Mm]anager|[Rr]equester|[Cc]aller|[Ee]mployee|[Cc]ustomer|[Cc]ontact)\\s+([A-Z][a-z]+ [A-Z][a-z]+(?:-[A-Z][a-z]+)?)");

    private final Supplier<Collection<String>> names;
    private final Supplier<Collection<String>> staffNames;
    private final Map<String, Pattern> compiled = new ConcurrentHashMap<>();

    @Autowired
    public PiiRedactor(Directory directory) {
        this(() -> directory.people().stream().filter(p -> p.role() != Person.Role.AI).map(Person::name).toList(),
                () -> directory.people().stream().filter(Person::staff).map(Person::name).toList());
    }

    /** With fixed names, for tests and tools that have no directory. */
    public PiiRedactor(Supplier<Collection<String>> names, Supplier<Collection<String>> staffNames) {
        this.names = names;
        this.staffNames = staffNames;
    }

    public String redact(String text, AppSettings.Privacy cfg) {
        return text == null ? null : redact(text, cfg, Set.of()).text();
    }

    /**
     * @param allowed more values to leave alone, compared case-insensitively, such as the requester's own name and
     *                the details in their own ticket
     */
    public Result redact(String text, AppSettings.Privacy cfg, Set<String> allowed) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (text == null || text.isEmpty() || !cfg.enabled) {
            return new Result(text, counts);
        }
        List<Finding> findings = find(text, cfg, allowed);
        StringBuilder out = new StringBuilder();
        int at = 0;
        for (Finding f : findings) {
            out.append(text, at, f.start()).append(f.placeholder());
            at = f.end();
            counts.merge(f.kind(), 1, Integer::sum);
        }
        out.append(text.substring(at));
        return new Result(out.toString(), counts);
    }

    /** Every value this would mask, for building an allow-list from a ticket's own text. */
    public Set<String> values(String text, AppSettings.Privacy cfg) {
        Set<String> out = new HashSet<>();
        if (text != null && cfg.enabled) {
            find(text, cfg, Set.of()).forEach(f -> out.add(f.value()));
        }
        return out;
    }

    /**
     * Non-overlapping findings in text order, without the allowed ones. When two overlap, the rule that runs first
     * keeps its kind: built-ins in the order listed, then custom rules.
     */
    public List<Finding> find(String text, AppSettings.Privacy cfg, Set<String> allowed) {
        List<Finding> all = new ArrayList<>();
        if (cfg.emails) {
            add(all, "Email", "[EMAIL]", EMAIL, text, 0);
        }
        if (cfg.financial) {
            for (Matcher m = CARD.matcher(text); m.find(); ) {
                if (luhn(m.group())) {
                    all.add(new Finding("Card number", "[CARD NUMBER]", m.start(), m.end(), m.group()));
                }
            }
            add(all, "Bank account", "[BANK ACCOUNT]", IBAN, text, 0);
            add(all, "Bank account", "[BANK ACCOUNT]", ACCOUNT, text, 1);
        }
        if (cfg.idNumbers) {
            for (Pattern p : List.of(SSN, AADHAAR, UK_NI, PAN)) {
                add(all, "ID number", "[ID NUMBER]", p, text, 0);
            }
        }
        if (cfg.employeeIds) {
            add(all, "Employee ID", "[EMPLOYEE ID]", EMPLOYEE_CONTEXT, text, 1);
            Pattern ids = compile(cfg.employeeIdPattern, false);
            if (ids != null) {
                add(all, "Employee ID", "[EMPLOYEE ID]", ids, text, 0);
            }
        }
        if (cfg.phones) {
            for (Matcher m = PHONE.matcher(text); m.find(); ) {
                long digits = m.group().chars().filter(Character::isDigit).count();
                if (digits >= 9 && digits <= 15 && !m.group().matches("\\d{4}-\\d{2}-\\d{2}.*")) {
                    all.add(new Finding("Phone", "[PHONE]", m.start(), m.end(), m.group()));
                }
            }
        }
        if (cfg.salary) {
            inSentencesWith(PAY_WORDS, text, (sentence, offset) -> {
                for (Matcher m = MONEY.matcher(sentence); m.find(); ) {
                    String v = m.group().trim();
                    all.add(new Finding("Salary", "[SALARY]", offset + m.start(), offset + m.start() + v.length(), v));
                }
            });
        }
        if (cfg.names) {
            for (String name : names.get()) {
                if (name != null && !name.isBlank()) {
                    add(all, "Person", "[PERSON]", compile("\\b" + Pattern.quote(name.trim()) + "\\b", false), text, 0);
                }
            }
            add(all, "Person", "[PERSON]", TITLED, text, 1);
            add(all, "Person", "[PERSON]", CONTEXT_NAME, text, 1);
        }
        for (AppSettings.PiiRule rule : cfg.customRules) {
            if (rule.enabled) {
                custom(all, rule, text);
            }
        }

        Set<String> keep = new HashSet<>();
        allowed.forEach(a -> keep.add(norm(a)));
        if (cfg.keepStaffNames) {
            staffNames.get().forEach(n -> keep.add(norm(n)));
        }
        List<Pattern> allowPatterns = cfg.allowList.stream().filter(e -> e != null && !e.isBlank()).map(PiiRedactor::glob).toList();
        Set<String> allowDigits = new HashSet<>();
        cfg.allowList.forEach(e -> {
            String d = digitsOnly(e);
            if (d != null) {
                allowDigits.add(d);
            }
        });
        all.removeIf(f -> keep.contains(norm(f.value()))
                || allowPatterns.stream().anyMatch(p -> p.matcher(f.value().trim()).matches())
                || allowDigits.contains(digitsOnly(f.value())));

        all.sort(Comparator.comparingInt(Finding::start));
        List<Finding> out = new ArrayList<>();
        int end = -1;
        for (Finding f : all) {
            if (f.start() >= end) {
                out.add(f);
                end = f.end();
            } else if (f.end() > end && out.get(out.size() - 1).start() == f.start()) {
                // Same start, longer match: keep the first rule's kind but cover the whole span.
                Finding prev = out.remove(out.size() - 1);
                out.add(new Finding(prev.kind(), prev.placeholder(), prev.start(), f.end(), text.substring(prev.start(), f.end())));
                end = f.end();
            }
        }
        return out;
    }

    private void custom(List<Finding> all, AppSettings.PiiRule rule, String text) {
        Pattern p = compile(rule.pattern, !rule.caseSensitive);
        if (p == null) {
            return;
        }
        String placeholder = placeholder(rule);
        // With a capture group, only the group is masked: "badge #(\d+)" keeps the word "badge".
        int group = p.matcher("").groupCount() > 0 ? 1 : 0;
        List<String> words = rule.contextWords.stream().filter(w -> w != null && !w.isBlank()).toList();
        if (words.isEmpty()) {
            add(all, rule.name, placeholder, p, text, group);
            return;
        }
        Pattern context = compile("\\b(?:" + String.join("|", words.stream().map(w -> Pattern.quote(w.trim())).toList()) + ")\\b", true);
        inSentencesWith(context, text, (sentence, offset) -> {
            for (Matcher m = p.matcher(sentence); m.find(); ) {
                if (m.group(group) != null) {
                    all.add(new Finding(rule.name, placeholder, offset + m.start(group), offset + m.end(group), m.group(group)));
                }
            }
        });
    }

    /** "[BADGE NUMBER]" from a rule named "Badge number", unless the rule gives its own. */
    public static String placeholder(AppSettings.PiiRule rule) {
        if (rule.placeholder != null && !rule.placeholder.isBlank()) {
            return rule.placeholder.trim();
        }
        return "[" + rule.name.trim().toUpperCase(Locale.ROOT) + "]";
    }

    /** Throws with a readable message when a pattern doesn't compile, for validating settings. */
    public static void check(String name, String pattern) {
        try {
            Pattern.compile(pattern);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("The pattern for \"" + name + "\" isn't a valid regular expression: "
                    + e.getDescription() + ".");
        }
        if (Pattern.compile(pattern).matcher("").matches()) {
            throw new IllegalArgumentException("The pattern for \"" + name + "\" matches empty text, so it would match everywhere.");
        }
    }

    private interface SentenceVisitor {
        void visit(String sentence, int offset);
    }

    private static void inSentencesWith(Pattern words, String text, SentenceVisitor visitor) {
        for (Matcher s = SENTENCE.matcher(text); s.find(); ) {
            if (words.matcher(s.group()).find()) {
                visitor.visit(s.group(), s.start());
            }
        }
    }

    private static void add(List<Finding> out, String kind, String placeholder, Pattern p, String text, int group) {
        if (p == null) {
            return;
        }
        for (Matcher m = p.matcher(text); m.find(); ) {
            if (m.group(group) != null && m.end(group) > m.start(group)) {
                out.add(new Finding(kind, placeholder, m.start(group), m.end(group), m.group(group)));
            }
        }
    }

    private Pattern compile(String pattern, boolean ignoreCase) {
        if (pattern == null || pattern.isBlank()) {
            return null;
        }
        return compiled.computeIfAbsent((ignoreCase ? "i:" : "c:") + pattern, k -> {
            try {
                return Pattern.compile(pattern, ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);
            } catch (PatternSyntaxException e) {
                return null;
            }
        });
    }

    /** An allow-list entry: exact text, case-insensitive, where * matches anything, as in *@support.acme.example. */
    static Pattern glob(String entry) {
        String[] parts = (entry == null ? "" : entry.trim()).split("\\*", -1);
        StringBuilder re = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                re.append(".*");
            }
            re.append(Pattern.quote(parts[i]));
        }
        return Pattern.compile(re.toString(), Pattern.CASE_INSENSITIVE);
    }

    /** Phone-like entries also match by digits alone, so "+1 800 555 0100" allows "+1-800-555-0100". */
    static String digitsOnly(String s) {
        if (s == null || s.chars().anyMatch(Character::isLetter) || s.contains("*")) {
            return null;
        }
        String d = s.replaceAll("\\D", "");
        return d.length() >= 7 ? d : null;
    }

    static boolean luhn(String number) {
        String d = number.replaceAll("[ -]", "");
        int sum = 0;
        boolean dbl = false;
        for (int i = d.length() - 1; i >= 0; i--) {
            int n = d.charAt(i) - '0';
            if (dbl) {
                n *= 2;
                if (n > 9) {
                    n -= 9;
                }
            }
            sum += n;
            dbl = !dbl;
        }
        return sum % 10 == 0 && !d.chars().allMatch(c -> c == d.charAt(0));
    }

    private static String norm(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }
}
