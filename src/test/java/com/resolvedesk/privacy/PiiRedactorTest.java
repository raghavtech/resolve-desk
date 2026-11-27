package com.resolvedesk.privacy;

import com.resolvedesk.config.AppSettings;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PiiRedactorTest {
    final PiiRedactor redactor = new PiiRedactor(() -> List.of("Alex Johnson", "Chloe Martin", "Grace Kim"),
            () -> List.of("Grace Kim"));

    private String mask(String text) {
        return redactor.redact(text, new AppSettings.Privacy());
    }

    @Test
    void masksEachBuiltInKind() {
        assertThat(mask("Mail jane.doe@example.com or call +44 20 7946 0958."))
                .isEqualTo("Mail [EMAIL] or call [PHONE].");
        assertThat(mask("SSN 078-05-1120, Aadhaar 2345 6789 0123, NI AB 12 34 56 C, PAN ABCDE1234F."))
                .isEqualTo("SSN [ID NUMBER], Aadhaar [ID NUMBER], NI [ID NUMBER], PAN [ID NUMBER].");
        assertThat(mask("Employee ID 88231 and badge holder E1042.")).isEqualTo("Employee ID [EMPLOYEE ID] and badge holder [EMPLOYEE ID].");
        assertThat(mask("Card 4111 1111 1111 1111, IBAN DE89 3704 0044 0532 0130 00, account number 12345678."))
                .isEqualTo("Card [CARD NUMBER], IBAN [BANK ACCOUNT], account number [BANK ACCOUNT].");
        assertThat(mask("Her base salary is $92,000 and the bonus is 3 LPA."))
                .isEqualTo("Her base salary is [SALARY] and the bonus is [SALARY].");
        assertThat(mask("Called Alex Johnson. Ms. Priya Raman approved. Customer Emma Clarke replied."))
                .isEqualTo("Called [PERSON]. Ms. [PERSON] approved. Customer [PERSON] replied.");
    }

    @Test
    void leavesOrdinaryServiceDeskTextAlone() {
        String text = "INC0010043 on 2026-03-01: install GlobalProtect 6.2.1 from Company Portal or Self Service. "
                + "Call the service desk at ext. 4357. Refunds up to $500 need no approval. Raised the v1 limit from 100 "
                + "to 300 req/min. Use employer code 12345. Gateway 10.20.30.40 on port 443. Card ending 4242. "
                + "Customer Portal moved to app.acme.example.";
        assertThat(mask(text)).isEqualTo(text);
        assertThat(mask("For refunds over $500, raise a request to Finance.")).doesNotContain("[SALARY]");
        assertThat(mask("She got a raise of $5,000.")).isEqualTo("She got a raise of [SALARY].");
        // A card-length number that fails the Luhn check isn't a card.
        assertThat(mask("Order 4111 1111 1111 1112 shipped.")).doesNotContain("[CARD NUMBER]");
    }

    @Test
    void allowListAndStaffNamesStay() {
        AppSettings.Privacy cfg = new AppSettings.Privacy();
        cfg.allowList = List.of("servicedesk@acme.example", "*@support.acme.example", "+1 800 555 0100");
        String text = "Email servicedesk@acme.example or vpn@support.acme.example, call +1-800-555-0100, not +1 800 555 0199. "
                + "My manager Grace Kim approved. Alex Johnson asked.";
        assertThat(redactor.redact(text, cfg)).isEqualTo("Email servicedesk@acme.example or vpn@support.acme.example, "
                + "call +1-800-555-0100, not [PHONE]. My manager Grace Kim approved. [PERSON] asked.");
        cfg.keepStaffNames = false;
        assertThat(redactor.redact(text, cfg)).contains("My manager [PERSON] approved");
        // The requester's own details can be allowed for one call, for answers that go back to them.
        assertThat(redactor.redact("Alex Johnson, alex@acme.example", cfg, Set.of("alex johnson", "ALEX@acme.example")).text())
                .isEqualTo("Alex Johnson, alex@acme.example");
    }

    @Test
    void eachKindCanBeSwitchedOffAndAllOfIt() {
        AppSettings.Privacy cfg = new AppSettings.Privacy();
        cfg.emails = false;
        assertThat(redactor.redact("a@b.com, 078-05-1120", cfg)).isEqualTo("a@b.com, [ID NUMBER]");
        cfg.enabled = false;
        assertThat(redactor.redact("a@b.com, 078-05-1120", cfg)).isEqualTo("a@b.com, 078-05-1120");
        cfg.enabled = true;
        cfg.employeeIdPattern = "";
        assertThat(redactor.redact("Badge E1042", cfg)).isEqualTo("Badge E1042");
    }

    @Test
    void customRulesAddNewKinds() {
        AppSettings.Privacy cfg = new AppSettings.Privacy();
        AppSettings.PiiRule badge = new AppSettings.PiiRule();
        badge.name = "Badge number";
        badge.pattern = "#?(\\d{5})";
        badge.contextWords = List.of("badge");
        AppSettings.PiiRule passport = new AppSettings.PiiRule();
        passport.name = "Passport";
        passport.pattern = "\\b[A-Z]\\d{7}\\b";
        passport.placeholder = "[PASSPORT]";
        passport.caseSensitive = true;
        cfg.customRules = List.of(badge, passport);

        assertThat(redactor.redact("My badge #48213 stopped working. Order 48213 shipped. Passport K1234567.", cfg))
                .isEqualTo("My badge #[BADGE NUMBER] stopped working. Order 48213 shipped. Passport [PASSPORT].");
        assertThat(redactor.redact("passport k1234567", cfg)).isEqualTo("passport k1234567");
        badge.enabled = false;
        assertThat(redactor.redact("My badge #48213", cfg)).isEqualTo("My badge #48213");
        assertThat(redactor.find("Passport K1234567", cfg, Set.of())).extracting(PiiRedactor.Finding::kind).containsExactly("Passport");

        assertThatThrownBy(() -> PiiRedactor.check("Broken", "([a-z")).hasMessageContaining("\"Broken\" isn't a valid");
        assertThatThrownBy(() -> PiiRedactor.check("Empty", "\\d*")).hasMessageContaining("matches empty text");
    }

    /**
     * The sample corpus is real-looking service desk text with personal details seeded into a few tickets. The
     * detector must find exactly those, and nothing in the product names, dates, versions or limits around them.
     */
    @Test
    void findsExactlyTheSeededDetailsInTheSampleCorpus() throws Exception {
        PiiRedactor real = new PiiRedactor(new com.resolvedesk.org.Directory(
                new com.resolvedesk.config.SettingsService(java.nio.file.Files.createTempDirectory("pii").toString())));
        AppSettings.Privacy cfg = new AppSettings.Privacy();
        JsonMapper json = JsonMapper.builder().build();
        Set<String> found = new TreeSet<>();
        for (String file : List.of("incidents/sample-tickets.json", "incidents/sample-articles.json")) {
            JsonNode root = json.readTree(new ClassPathResource(file).getInputStream());
            for (JsonNode row : root) {
                StringBuilder text = new StringBuilder();
                row.properties().forEach(e -> text.append(e.getValue().toString()).append('\n'));
                real.find(text.toString().replace("\\\"", "\""), cfg, Set.of()).forEach(f -> found.add(f.value()));
            }
        }
        JsonNode golden = json.readTree(new ClassPathResource("eval/golden-set.json").getInputStream());
        Set<String> seeded = new TreeSet<>();
        golden.path("pii").forEach(v -> seeded.add(v.asString()));
        assertThat(found).isEqualTo(seeded);
    }
}
