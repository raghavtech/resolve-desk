package com.resolvedesk.incident;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.rerank.CrossEncoderReranker;
import com.resolvedesk.rerank.RerankerModels;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Real Lucene, fusion and recency. Only Ollama is faked. */
class IncidentSearchTest {
    static final Instant NOW = Instant.parse("2026-11-26T12:00:00Z");

    @TempDir Path temp;
    SettingsService settings;
    FakeOllama ollama;
    IncidentIndex index;
    IncidentSearchService search;
    TicketService tickets;
    KnowledgeIndex kb;
    KnowledgeService knowledge;
    ChangeService changes;
    /** The search clock. Tests that check expiry move it forward. */
    volatile Instant now = NOW;

    static class FakeOllama extends OllamaClient {
        final AtomicReference<String> rewriteReply = new AtomicReference<>("{\"queries\": []}");
        final AtomicReference<String> draftReply = new AtomicReference<>("{}");
        volatile RuntimeException rewriteFailure;
        volatile RuntimeException draftFailure;

        FakeOllama(SettingsService s) {
            super(s);
        }

        @Override
        public List<float[]> embed(String model, List<String> inputs, int numCtx) {
            List<float[]> out = new ArrayList<>();
            for (String text : inputs) {
                float[] v = new float[32];
                for (String w : text.toLowerCase().replaceAll("search_(query|document): ", "").split("\\W+")) {
                    if (w.length() > 2) {
                        v[Math.floorMod(w.hashCode(), v.length)] += 1;
                    }
                }
                v[0] += 0.01f;
                out.add(v);
            }
            return out;
        }

        @Override
        protected String doChatJson(String model, String system, String user, int maxTokens) {
            if (system.equals(KnowledgeService.DRAFT_SYSTEM)) {
                if (draftFailure != null) {
                    throw draftFailure;
                }
                return draftReply.get();
            }
            if (rewriteFailure != null) {
                throw rewriteFailure;
            }
            return rewriteReply.get();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        settings = new SettingsService(temp.toString());
        AppSettings s = new AppSettings();
        s.incidents.rerankEnabled = false;
        s.incidents.rewriteEnabled = false;
        settings.update(s);
        ollama = new FakeOllama(settings);
        index = new IncidentIndex(settings, ollama);
        kb = new KnowledgeIndex(settings, ollama);
        changes = new ChangeService(settings, index, kb);
        changes.setClock(() -> now);
        search = new IncidentSearchService(settings, index, kb, ollama,
                new CrossEncoderReranker(new RerankerModels(settings)), new QueryRewriter(ollama), changes,
                new com.resolvedesk.privacy.PiiRedactor(new com.resolvedesk.org.Directory(settings)));
        search.setClock(() -> now);
        tickets = new TicketService(index);
        tickets.setClock(() -> NOW);
        knowledge = new KnowledgeService(settings, kb, index, search, ollama);
        knowledge.setClock(() -> now);
    }

    @AfterEach
    void tearDown() {
        index.close();
        kb.close();
    }

    private static Ticket resolved(String number, Ticket.Category c, String shortDesc, String desc, String fix, int daysAgo) {
        return resolved(number, c, shortDesc, desc, fix, daysAgo, null, null);
    }

    private static Ticket resolved(String number, Ticket.Category c, String shortDesc, String desc, String fix, int daysAgo,
                                   String product, String location) {
        Instant at = NOW.minus(Duration.ofDays(daysAgo));
        return new Ticket(number, c, Ticket.State.RESOLVED, shortDesc, desc, fix, "Desk", product, location, null,
                at.minusSeconds(3600), at, null, null, null, null);
    }

    private IncidentSearchResult query(String shortDesc, String desc, String category, Boolean recency) {
        return search.search(new IncidentQuery(shortDesc, desc, category, null, null, null, recency, null, null, null, null, null));
    }

    @Test
    void decayHalvesEveryHalfLife() {
        assertThat(Recency.decay(0, 180)).isEqualTo(1.0);
        assertThat(Recency.decay(180, 180)).isCloseTo(0.5, within(1e-9));
        assertThat(Recency.decay(360, 180)).isCloseTo(0.25, within(1e-9));
        assertThat(Recency.ageDays(NOW.plusSeconds(86400), NOW)).isZero();
    }

    @Test
    void recencyScalesRelevanceButNeverBelowTheFloor() {
        assertThat(Recency.combine(0.8, 1.0, 0.5)).isCloseTo(0.8, within(1e-9));
        assertThat(Recency.combine(0.8, 0.0, 0.5)).isCloseTo(0.4, within(1e-9));
        assertThat(Recency.combine(0.8, 0.0, 0.0)).isCloseTo(0.8, within(1e-9));
        // An unrelated ticket stays unrelated however new it is.
        assertThat(Recency.combine(0.0, 1.0, 1.0)).isZero();
    }

    @Test
    void newerFixOutranksAnOlderSlightlyBetterTextMatch() {
        index.upsert(List.of(
                resolved("INC0000001", Ticket.Category.IT, "VPN not connecting from home",
                        "VPN client fails to connect from home, VPN gateway unreachable", "Reinstall AnyConnect", 1500),
                resolved("INC0000002", Ticket.Category.IT, "VPN not connecting",
                        "Cannot connect remotely", "Install GlobalProtect", 30)));

        IncidentSearchResult off = query("VPN not connecting from home", "VPN gateway unreachable", "IT", false);
        assertThat(off.hits().get(0).number()).isEqualTo("INC0000001");

        IncidentSearchResult on = query("VPN not connecting from home", "VPN gateway unreachable", "IT", true);
        assertThat(on.hits().get(0).number()).isEqualTo("INC0000002");
        assertThat(on.hits().get(0).relevanceRank()).isEqualTo(2);
        assertThat(on.hits().get(0).recency()).isGreaterThan(on.hits().get(1).recency());
        assertThat(on.trace()).anyMatch(s -> s.name().equals("Recency") && s.detail().contains("2 moved"));
    }

    @Test
    void unrelatedRecentTicketDoesNotBeatARelevantOldOne() {
        index.upsert(List.of(
                resolved("INC0000001", Ticket.Category.IT, "Printer jobs stuck in queue", "print spooler queue stuck printer",
                        "Restart spooler", 900),
                resolved("INC0000002", Ticket.Category.IT, "Laptop camera black in Teams", "camera privacy", "Allow camera", 1)));
        IncidentSearchResult r = query("Printer queue stuck", "print jobs stuck in the printer queue", "IT", true);
        assertThat(r.hits().get(0).number()).isEqualTo("INC0000001");
    }

    @Test
    void searchesOnlyResolvedTicketsInTheSameCategoryAndSkipsTheTicketItself() {
        index.upsert(List.of(
                resolved("INC0000001", Ticket.Category.IT, "Payslip portal login fails", "payslip", "Reset", 10),
                resolved("HRC0000001", Ticket.Category.HR, "Where is my payslip", "payslip download", "Use Workday", 10),
                new Ticket("HRC0000002", Ticket.Category.HR, Ticket.State.NEW, "Where is my payslip", "payslip", null,
                        null, null, null, null, NOW, null, null, null, null, null)));
        IncidentSearchResult r = search.search(new IncidentQuery("payslip", "where is my payslip", "HR", null, null, null,
                null, null, "HRC0000001", null, null, null));
        assertThat(r.hits()).isEmpty();

        r = query("payslip", "where is my payslip", "HR", null);
        assertThat(r.hits()).extracting(IncidentSearchResult.Hit::number).containsExactly("HRC0000001");

        AppSettings s = settings.get();
        s.incidents.sameCategoryOnly = false;
        settings.update(s);
        r = query("payslip", "where is my payslip", "HR", null);
        assertThat(r.hits()).extracting(IncidentSearchResult.Hit::number).containsExactlyInAnyOrder("HRC0000001", "INC0000001");
    }

    @Test
    void maxAgeDropsIncidentsThatAreTooOld() {
        index.upsert(List.of(
                resolved("INC0000001", Ticket.Category.IT, "Outlook mailbox full", "mailbox full", "PST archive", 1600),
                resolved("INC0000002", Ticket.Category.IT, "Outlook mailbox full warning", "mailbox", "Online archive", 100)));
        AppSettings s = settings.get();
        s.incidents.maxAgeDays = 365;
        settings.update(s);
        assertThat(query("Mailbox full", null, "IT", null).hits()).extracting(IncidentSearchResult.Hit::number)
                .containsExactly("INC0000002");
    }

    @Test
    void rewrittenQueriesFindIncidentsTheTicketWordingMisses() {
        index.upsert(List.of(resolved("INC0000001", Ticket.Category.IT, "GlobalProtect VPN gateway unreachable",
                "VPN tunnel fails", "Reinstall", 10)));
        // Vector search always returns its nearest neighbor, but the employee's words share no keyword with it.
        assertThat(query("can't get on the network from my house", null, "IT", null).hits())
                .allMatch(h -> h.keywordRank() == null);

        AppSettings s = settings.get();
        s.incidents.rewriteEnabled = true;
        settings.update(s);
        ollama.rewriteReply.set("{\"queries\": [\"VPN gateway unreachable\", \"remote VPN tunnel fails\"]}");
        IncidentSearchResult r = query("can't get on the network from my house", null, "IT", null);
        assertThat(r.queries()).hasSize(3);
        assertThat(r.hits()).extracting(IncidentSearchResult.Hit::number).containsExactly("INC0000001");
        assertThat(r.hits().get(0).keywordRank()).isEqualTo(1);
        assertThat(r.hits().get(0).matchedQueries()).isEqualTo(3);
    }

    @Test
    void aFailedRewriteFallsBackToTheTicketText() {
        index.upsert(List.of(resolved("INC0000001", Ticket.Category.IT, "Wi-Fi keeps dropping", "wifi", "Join Acme-Secure", 5)));
        AppSettings s = settings.get();
        s.incidents.rewriteEnabled = true;
        settings.update(s);
        ollama.rewriteFailure = new OllamaClient.UnavailableException("Cannot reach Ollama", null);
        IncidentSearchResult r = query("Wi-Fi keeps dropping", null, "IT", null);
        assertThat(r.hits()).hasSize(1);
        assertThat(r.warnings()).anyMatch(w -> w.contains("Query rewriting and expansion were skipped"));
    }

    @Test
    void rewriteParsingIgnoresJunkAndDuplicates() {
        assertThat(QueryRewriter.parseQueries("not json", 3, "x")).isEmpty();
        assertThat(QueryRewriter.parseQueries("{\"queries\": [\"a\", \"A\", \"\", 5, \"x\", \"b\", \"c\", \"d\"]}", 3, "x"))
                .containsExactly("a", "b", "c");
        assertThat(QueryRewriter.parseQueries("[\"one\"]", 3, "x")).containsExactly("one");
    }

    @Test
    void expansionParsingKeepsShortNewTerms() {
        String reply = "{\"expansions\": [\"pay stub\", \"Payslip\", \"pay statement\", \"a whole sentence about pay\", \"PAY STUB\"]}";
        assertThat(QueryRewriter.parseExpansions(reply, 5, "Where is my payslip?"))
                .containsExactly("pay stub", "pay statement");
        assertThat(QueryRewriter.parseExpansions(reply, 1, "payslip")).containsExactly("pay stub");
        assertThat(QueryRewriter.prompt(Ticket.Category.HR, "x", null, 0, 5)).contains("\"expansions\"").doesNotContain("\"queries\"");
    }

    @Test
    void expansionTermsFindIncidentsThatUseOtherWords() {
        index.upsert(List.of(
                resolved("HRC0000001", Ticket.Category.HR, "Need copies of my pay stubs", "bank wants them", "Workday > Pay", 30),
                resolved("HRC0000002", Ticket.Category.HR, "Parental leave question", "baby due", "Workday > Absence", 30)));
        AppSettings s = settings.get();
        s.incidents.rerankEnabled = false;
        settings.update(s);

        IncidentSearchResult plain = search.search(new IncidentQuery("payslip missing", null, "HR", false, false,
                null, null, null, null, null, null, null));
        assertThat(plain.hits()).allMatch(h -> h.keywordRank() == null);

        ollama.rewriteReply.set("{\"queries\": [], \"expansions\": [\"pay stub\", \"pay statement\"]}");
        IncidentSearchResult expanded = search.search(new IncidentQuery("payslip missing", null, "HR", false, true,
                null, null, null, null, null, null, null));
        assertThat(expanded.expansions()).containsExactly("pay stub", "pay statement");
        IncidentSearchResult.Hit top = expanded.hits().get(0);
        assertThat(top.number()).isEqualTo("HRC0000001");
        assertThat(top.keywordRank()).isEqualTo(1);
        assertThat(top.expansionMatch()).isTrue();
        assertThat(expanded.trace()).anyMatch(st -> st.name().equals("Query expansion") && st.detail().contains("pay stub"));
    }

    private IncidentSearchResult withMetadata(String product, String location) {
        return search.search(new IncidentQuery("Printer not printing", "jobs never print", "IT", false, false, null,
                false, null, null, product, location, null));
    }

    @Test
    void metadataBoostPrefersTheSameProductAndLocationWithoutHidingOthers() {
        index.upsert(List.of(
                resolved("INC0000001", Ticket.Category.IT, "Printer not printing", "jobs never print", "Use PaperCut", 30, "Printing", "London"),
                resolved("INC0000002", Ticket.Category.IT, "Printer not printing jobs", "jobs never print at all", "Restart spooler", 30, "Printing", "New York"),
                resolved("INC0000003", Ticket.Category.IT, "Printer not printing", "jobs never print", "Unknown office", 30)));

        IncidentSearchResult none = withMetadata(null, null);
        assertThat(none.hits()).allMatch(h -> h.metadataMatch() == null);

        IncidentSearchResult london = withMetadata("printing", " London ");
        assertThat(london.hits()).extracting(IncidentSearchResult.Hit::number).first().isEqualTo("INC0000001");
        assertThat(london.hits()).hasSize(3);
        Map<String, Double> match = new java.util.HashMap<>();
        london.hits().forEach(h -> match.put(h.number(), h.metadataMatch()));
        assertThat(match).containsEntry("INC0000001", 1.0).containsEntry("INC0000002", 0.5).containsEntry("INC0000003", 0.5);
        assertThat(london.trace()).anyMatch(st -> st.name().equals("Metadata boost"));
    }

    @Test
    void metadataFilterModeKeepsOnlyExactMatches() {
        index.upsert(List.of(
                resolved("INC0000001", Ticket.Category.IT, "Printer not printing", "jobs", "PaperCut", 30, "Printing", "London"),
                resolved("INC0000002", Ticket.Category.IT, "Printer not printing", "jobs", "Spooler", 30, "Printing", "New York")));
        AppSettings s = settings.get();
        s.incidents.metadataMode = AppSettings.MetadataMode.FILTER;
        settings.update(s);
        assertThat(withMetadata(null, "LONDON").hits()).extracting(IncidentSearchResult.Hit::number).containsExactly("INC0000001");
        assertThat(index.stats().locations()).containsExactly("London", "New York");
    }

    @Test
    void importsCsvWithServiceNowColumnsQuotesAndNewlines() {
        String csv = "number,category,state,short_description,description,close_notes,assignment_group,sys_created_on,resolved_at\n"
                + "INC0000100,IT,Closed,\"VPN, again\",\"line one\nline \"\"two\"\"\",Reinstalled,Network,2024-01-02 10:00:00,2024-01-02\n"
                + ",HR,,Payslip,,,,,\n";
        TicketService.ImportReport r = tickets.importFile("export.csv", csv, false);
        assertThat(r.rows()).isEqualTo(2);
        assertThat(r.imported()).isEqualTo(2);
        assertThat(r.searchable()).isEqualTo(1);
        Ticket t = index.get("INC0000100");
        assertThat(t.shortDescription()).isEqualTo("VPN, again");
        assertThat(t.description()).isEqualTo("line one\nline \"two\"");
        assertThat(t.resolvedAt()).isEqualTo(Instant.parse("2024-01-02T00:00:00Z"));
        assertThat(index.list(Ticket.Category.HR, null, 0, 10).tickets().get(0).number()).isEqualTo("HRC0010001");
    }

    @Test
    void reportsBadRowsWithoutFailingTheImport() {
        String json = "[{\"short_description\": \"ok\", \"category\": \"IT\"}, {\"category\": \"IT\"}, "
                + "{\"short_description\": \"x\", \"category\": \"Legal\"}]";
        TicketService.ImportReport r = tickets.importFile("t.json", json, false);
        assertThat(r.imported()).isEqualTo(1);
        assertThat(r.errors()).hasSize(2);
    }

    @Test
    void sampleDataShowsRecencyWinningAndResolvedTicketsBecomeSearchable() {
        TicketService.ImportReport r = tickets.importSample(true);
        assertThat(r.errors()).isEmpty();
        assertThat(r.searchable()).isGreaterThan(30);
        assertThat(index.stats().newestResolved()).isBefore(NOW.minus(Duration.ofDays(1)));

        IncidentSearchResult vpn = query("VPN not connecting", "VPN won't connect from home", "IT", true);
        assertThat(vpn.hits().get(0).resolution()).contains("GlobalProtect");

        Ticket mine = tickets.create(new TicketService.NewTicket("Monitor flickers on USB-C dock",
                "External monitor flickering through the dock", "IT", "sam", "Laptop", "London"));
        assertThat(index.get(mine.number()).product()).isEqualTo("Laptop");
        assertThat(mine.number()).startsWith("INC").isNotEqualTo("INC0010080");
        assertThat(query("monitor flickering dock", null, "IT", null).hits())
                .noneMatch(h -> h.number().equals(mine.number()));

        tickets.resolve(mine.number(), new TicketService.Resolution("Update the dock firmware.", "EUC"));
        assertThat(query("monitor flickering dock", null, "IT", null).hits())
                .anyMatch(h -> h.number().equals(mine.number()));
    }

    private static IncidentSearchResult.Hit hit(String number, String resolution, String description, int ageDays) {
        return new IncidentSearchResult.Hit(1, 1, number, Ticket.Category.IT, "VPN", description, resolution, "Net",
                "VPN", null, NOW, NOW.minus(Duration.ofDays(ageDays)), ageDays, 1, 1, 0.9f, 1, false, 0.03, null, 1,
                null, 0.2, 0.6, null);
    }

    @Test
    void compressionDropsDescriptionsNoiseAndDuplicateFixes() {
        AppSettings.Incidents cfg = new AppSettings.Incidents();
        String fix = "Called user, no answer. 1. Uninstall AnyConnect. 2. Install GlobalProtect. Closing ticket.";
        List<IncidentSearchResult.Hit> hits = List.of(
                hit("INC1", fix, "A very long description ".repeat(40), 10),
                hit("INC2", "1. Uninstall AnyConnect. 2. Install GlobalProtect.", null, 40),
                hit("INC3", "Restart the print spooler.", null, 100));
        ResolutionService.Context c = ResolutionService.buildContext(hits, "vpn", cfg, null);
        assertThat(c.used()).containsExactly("INC1", "INC3");
        assertThat(c.sameFix()).containsEntry("INC1", List.of("INC2"));
        assertThat(c.merged()).isEqualTo(1);
        assertThat(c.text()).doesNotContain("long description").doesNotContain("Called user").doesNotContain("Closing ticket")
                .contains("1. Uninstall AnyConnect.\n2. Install GlobalProtect.").contains("same fix also resolved INC2");
        assertThat(c.text().length()).isLessThan(c.charsBefore() / 2);

        cfg.compressionEnabled = false;
        ResolutionService.Context full = ResolutionService.buildContext(hits, "vpn", cfg, null);
        assertThat(full.text()).contains("long description").contains("Called user");
        assertThat(full.used()).containsExactly("INC1", "INC2", "INC3");
    }

    @Test
    void barelyRelatedIncidentsStayOutOfThePromptButTheBestAlwaysGoesIn() {
        AppSettings.Incidents cfg = new AppSettings.Incidents();
        IncidentSearchResult.Hit weak = new IncidentSearchResult.Hit(2, 2, "INC9", Ticket.Category.IT, "Other", null,
                "Unrelated fix", null, null, null, NOW, NOW, 0, null, 1, 0.5f, 1, false, 0.01, 0.02f, 0.02, null, 1, 0.02, null);
        assertThat(ResolutionService.buildContext(List.of(hit("INC1", "Use GP", null, 5), weak), "vpn", cfg, null).used())
                .containsExactly("INC1");
        assertThat(ResolutionService.buildContext(List.of(weak), "vpn", cfg, null).used()).containsExactly("INC9");
    }

    @Test
    void aRelevantCurrentFixSupersedesOutdatedOnes() {
        AppSettings.Incidents cfg = new AppSettings.Incidents();
        List<IncidentSearchResult.Hit> hits = List.of(
                hit("INC1", "Install GlobalProtect.", null, 20),
                hit("INC2", "Reinstall AnyConnect from the share.", null, 1500));
        ResolutionService.Context c = ResolutionService.buildContext(hits, "vpn", cfg, null);
        assertThat(c.used()).containsExactly("INC1");
        assertThat(c.supersededBy()).containsEntry("INC2", "INC1");
        assertThat(c.text()).contains("(20 days ago, current)");

        // Only outdated incidents: keep them, labeled, since nothing newer applies.
        ResolutionService.Context old = ResolutionService.buildContext(List.of(hits.get(1)), "vpn", cfg, null);
        assertThat(old.used()).containsExactly("INC2");
        assertThat(old.text()).contains("MAY BE OUTDATED");

        cfg.supersedeOutdated = false;
        assertThat(ResolutionService.buildContext(hits, "vpn", cfg, null).used()).containsExactly("INC1", "INC2");
    }

    @Test
    void flagsCitationsOfIncidentsThatWereNeverRetrieved() {
        assertThat(ResolutionService.unknownCitations("Do X [INC1]. Do Y [INC0010043] and [CS0001].",
                List.of("INC1", "CS0001"))).containsExactly("INC0010043");
    }

    @Test
    void longNotesKeepRelevantSentencesAndEveryStep() {
        AppSettings.Incidents cfg = new AppSettings.Incidents();
        cfg.compressAboveChars = 50;
        cfg.compressKeepSentences = 1;
        String notes = "The VPN gateway was retired in the migration. We had lunch while waiting for the vendor. "
                + "Teams meeting moved twice. 1. Install GlobalProtect. 2. Sign in.";
        ContextCompressor.SentenceScorer scorer = (q, sentences) -> {
            float[] out = new float[sentences.size()];
            for (int i = 0; i < out.length; i++) {
                out[i] = sentences.get(i).contains("VPN") ? 0.9f : 0.001f;
            }
            return out;
        };
        ContextCompressor.Trimmed t = ContextCompressor.trim(notes, "vpn down", cfg, scorer);
        assertThat(t.text()).isEqualTo("The VPN gateway was retired in the migration.\n1. Install GlobalProtect.\n2. Sign in.");
        assertThat(t.dropped()).isEqualTo(2);
        // Short notes and a missing scorer leave the text alone, apart from noise.
        assertThat(ContextCompressor.trim(notes, "vpn", cfg, null).dropped()).isZero();
        assertThat(ContextCompressor.trim("Thanks! Resolved.", "x", cfg, scorer).text()).isEqualTo("Thanks! Resolved.");
    }

    @Test
    void contextListsDatesAndPromptFillIsOnePass() {
        AppSettings.Incidents cfg = new AppSettings.Incidents();
        cfg.contextIncidents = 1;
        cfg.supersedeOutdated = false;
        ResolutionService.Context c = ResolutionService.buildContext(List.of(hit("INC1", "Use GP", null, 400),
                hit("INC2", "Something else entirely", null, 5)), "vpn", cfg, null);
        assertThat(c.used()).containsExactly("INC1");
        assertThat(c.text()).contains("[INC1] IT, resolved 2025-10-22 (13 months ago, MAY BE OUTDATED), group Net, product VPN")
                .contains("Resolution: Use GP").doesNotContain("INC2");
        assertThat(ResolutionService.fill("{articles}|{incidents}|{ticket}", "A", "has {ticket}", "T")).isEqualTo("A|has {ticket}|T");
        // A template saved before articles existed still gets them, in front of the incidents.
        assertThat(ResolutionService.fill("{incidents}|{ticket}", "A", "I", "T")).isEqualTo("Knowledge articles:\nA\n\nPast incidents:\nI|T");
        assertThat(ResolutionService.fill("{incidents}|{ticket}", "(none)", "I", "T")).isEqualTo("I|T");
        assertThat(Map.of("age", ResolutionService.age(900))).containsEntry("age", "2.5 years ago");
    }


    // ---- Knowledge articles ------------------------------------------------------------------------------------

    private static Article article(String number, Article.State state, boolean active, String title, String steps,
                                   Instant validTo) {
        return new Article(number, Ticket.Category.IT, state, active, title, "VPN gateway unreachable from home",
                null, steps, List.of("vpn"), "VPN", null, "Net", List.of(), NOW.minus(Duration.ofDays(30)),
                NOW.minus(Duration.ofDays(30)), state == Article.State.PUBLISHED ? NOW.minus(Duration.ofDays(30)) : null,
                validTo);
    }

    private IncidentSearchResult vpnQuery() {
        return query("VPN not connecting from home", "VPN gateway unreachable", "IT", null);
    }

    @Test
    void onlyPublishedActiveUnexpiredArticlesAreSearched() {
        kb.upsert(List.of(
                article("KB0000001", Article.State.PUBLISHED, true, "VPN won't connect", "1. Install GlobalProtect.", null),
                article("KB0000002", Article.State.DRAFT, true, "VPN won't connect draft", "1. Draft step.", null),
                article("KB0000003", Article.State.REVIEW, true, "VPN won't connect review", "1. Review step.", null),
                article("KB0000004", Article.State.RETIRED, false, "VPN won't connect retired", "1. AnyConnect.", null),
                article("KB0000005", Article.State.PUBLISHED, false, "VPN won't connect inactive", "1. Inactive.", null),
                article("KB0000006", Article.State.PUBLISHED, true, "VPN won't connect expired", "1. Expired.", NOW.minusSeconds(60)),
                article("KB0000007", Article.State.PUBLISHED, true, "VPN won't connect until tomorrow", "1. Soon gone.", NOW.plus(Duration.ofDays(1)))));
        IncidentSearchResult r = vpnQuery();
        assertThat(r.articles()).extracting(IncidentSearchResult.ArticleHit::number)
                .containsExactlyInAnyOrder("KB0000001", "KB0000007");
        assertThat(r.knowledge().searched()).isTrue();
        assertThat(r.knowledge().covered()).isTrue();
        assertThat(kb.stats(NOW).usable()).isEqualTo(2);

        // The valid-to date is checked at query time, so an article expires without anyone touching it.
        now = NOW.plus(Duration.ofDays(2));
        assertThat(vpnQuery().articles()).extracting(IncidentSearchResult.ArticleHit::number).containsExactly("KB0000001");
    }

    @Test
    void anUndocumentedIssueIsReportedAsNotCovered() {
        kb.upsert(List.of(new Article("KB0000001", Ticket.Category.IT, Article.State.PUBLISHED, true,
                "Printer jobs stuck", "Print queue stuck", null, "1. Restart the spooler.", List.of(), null, null, null,
                List.of(), NOW, NOW, NOW, null)));
        IncidentSearchResult r = vpnQuery();
        assertThat(r.knowledge().searched()).isTrue();
        // Without the reranker, coverage needs at least a keyword match, since vector search always returns something.
        assertThat(r.knowledge().covered()).isFalse();

        AppSettings s = settings.get();
        s.knowledge.enabled = false;
        settings.update(s);
        assertThat(vpnQuery().knowledge().searched()).isFalse();
        assertThat(vpnQuery().articles()).isEmpty();
    }

    @Test
    void articlesAreSearchedEvenWithNoTickets() {
        kb.upsert(List.of(article("KB0000001", Article.State.PUBLISHED, true, "VPN won't connect", "1. Install GP.", null)));
        assertThat(vpnQuery().articles()).hasSize(1);
        assertThat(vpnQuery().hits()).isEmpty();
    }

    private static KnowledgeService.ArticleInput input(String title, String steps) {
        return new KnowledgeService.ArticleInput(title, "IT", "VPN gateway unreachable from home", null, steps,
                List.of("vpn", " vpn ", ""), "VPN", null, "me", null, null, null);
    }

    @Test
    void workflowControlsWhatSearchCanSee() {
        Article a = knowledge.create(input("VPN won't connect from home", "1. Install GlobalProtect."));
        assertThat(a.state()).isEqualTo(Article.State.DRAFT);
        assertThat(a.keywords()).containsExactly("vpn");
        assertThat(vpnQuery().articles()).isEmpty();

        knowledge.setState(a.number(), Article.State.REVIEW);
        assertThat(vpnQuery().articles()).isEmpty();

        Article published = knowledge.setState(a.number(), Article.State.PUBLISHED);
        assertThat(published.active()).isTrue();
        assertThat(published.publishedAt()).isEqualTo(NOW);
        assertThat(vpnQuery().articles()).extracting(IncidentSearchResult.ArticleHit::number).containsExactly(a.number());

        // Editing a published article updates it in place and keeps it live.
        Article edited = knowledge.update(a.number(), input("VPN won't connect from home", "1. Install GlobalProtect.\n2. Sign in."));
        assertThat(edited.state()).isEqualTo(Article.State.PUBLISHED);
        assertThat(vpnQuery().articles().get(0).steps()).contains("2. Sign in.");

        Article retired = knowledge.setState(a.number(), Article.State.RETIRED);
        assertThat(retired.active()).isFalse();
        assertThat(vpnQuery().articles()).isEmpty();
        assertThat(knowledge.create(input("Other", "1. x")).number()).isNotEqualTo(a.number());
    }

    @Test
    void anExpiredArticleCannotBePublished() {
        Article a = knowledge.create(new KnowledgeService.ArticleInput("T", "IT", null, null, "1. x", null, null, null,
                null, null, "2026-01-01", null));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> knowledge.setState(a.number(), Article.State.PUBLISHED))
                .hasMessageContaining("valid-to");
    }

    @Test
    void draftsAnArticleFromATicketAndSimilarIncidentsAndKeepsItOutOfSearch() {
        index.upsert(List.of(resolved("INC0000001", Ticket.Category.IT, "Outlook not syncing new email",
                "new Outlook shows no new mail", "1. Sign out. 2. Delete EBWebView. 3. Sign in.", 20, "Email", null)));
        Ticket t = tickets.create(new TicketService.NewTicket("Outlook stopped receiving email",
                "No new mail in new Outlook since yesterday", "IT", "sam", "Email", "London"));
        ollama.draftReply.set("{\"title\": \"New Outlook stops receiving email\", \"symptoms\": \"No new mail.\", "
                + "\"cause\": \"Corrupted cache\", \"steps\": [\"1. Sign out of Outlook\", \"Delete the EBWebView folder\", \"Sign in again\"], "
                + "\"keywords\": [\"outlook\", \"email sync\"]}");

        KnowledgeService.DraftResult d = knowledge.draft(new KnowledgeService.DraftRequest(t.number(), null, null, null, null, null, null));
        assertThat(d.generated()).isTrue();
        Article a = d.article();
        assertThat(a.state()).isEqualTo(Article.State.DRAFT);
        assertThat(a.number()).startsWith("KB");
        assertThat(a.steps()).isEqualTo("1. Sign out of Outlook\n2. Delete the EBWebView folder\n3. Sign in again");
        assertThat(a.product()).isEqualTo("Email");
        assertThat(a.location()).isEqualTo("London");
        assertThat(d.sources()).containsExactly(t.number(), "INC0000001");
        assertThat(a.author()).contains("Review before publishing");
        assertThat(kb.get(a.number())).isNotNull();
        assertThat(query("Outlook stopped receiving email", null, "IT", null).articles()).isEmpty();
    }

    @Test
    void aFailedDraftFallsBackToTheTicketsOwnWords() {
        ollama.draftFailure = new OllamaClient.UnavailableException("Cannot reach Ollama", null);
        KnowledgeService.DraftResult d = knowledge.draft(new KnowledgeService.DraftRequest(null, "Badge doesn't open door",
                "Badge stopped working", "HR", null, null, "1. Re-encode the badge at reception."));
        assertThat(d.generated()).isFalse();
        assertThat(d.warning()).contains("couldn't write a draft");
        assertThat(d.article().title()).isEqualTo("Badge doesn't open door");
        assertThat(d.article().steps()).isEqualTo("1. Re-encode the badge at reception.");

        ollama.draftFailure = null;
        ollama.draftReply.set("{\"title\": \"\", \"steps\": []}");
        assertThat(knowledge.draft(new KnowledgeService.DraftRequest(null, "x", null, "IT", null, null, null)).generated()).isFalse();
    }

    @Test
    void articlesLeadThePromptAndSupersedeOutdatedIncidents() {
        AppSettings.Incidents ic = new AppSettings.Incidents();
        AppSettings.Knowledge kc = new AppSettings.Knowledge();
        var good = new IncidentSearchResult.ArticleHit(1, 1, "KB1", Ticket.Category.IT, "VPN won't connect", "Spins",
                "AnyConnect retired", "1. Install GP.", List.of(), "VPN", null, NOW, 30, 1, 1, 1, false, 0.03, 0.9f, 0.9,
                null, 0.9, 0.9, null);
        var weak = new IncidentSearchResult.ArticleHit(2, 2, "KB2", Ticket.Category.IT, "Printers", null, null,
                "1. Restart.", List.of(), null, null, NOW, 30, null, 2, 1, false, 0.01, 0.01f, 0.01, null, 0.9, 0.01, null);
        ResolutionService.ArticleContext a = ResolutionService.buildArticleContext(List.of(good, weak), ic, kc);
        assertThat(a.used()).containsExactly("KB1");
        assertThat(a.text()).contains("[KB1] Knowledge article, published, IT").contains("Applies when: Spins")
                .contains("Cause: AnyConnect retired").contains("Steps:\n1. Install GP.");

        ResolutionService.Context c = ResolutionService.buildContext(
                List.of(hit("INC9", "Reinstall AnyConnect", null, 1500)), "vpn", ic, null, "KB1");
        assertThat(c.supersededBy()).containsEntry("INC9", "KB1");
        assertThat(c.used()).isEmpty();
    }

    @Test
    void sampleArticlesIncludeUnusableOnesThatSearchIgnores() {
        KnowledgeService.ImportReport r = knowledge.importSample();
        assertThat(r.errors()).isEmpty();
        assertThat(r.imported()).isEqualTo(12);
        assertThat(r.usable()).isEqualTo(7);
        IncidentSearchResult vpn = vpnQuery();
        assertThat(vpn.articles()).extracting(IncidentSearchResult.ArticleHit::number).contains("KB0010001")
                .doesNotContain("KB0010008");
        IncidentSearchResult outlook = query("New Outlook not syncing email", null, "IT", null);
        assertThat(outlook.articles()).extracting(IncidentSearchResult.ArticleHit::number).doesNotContain("KB0010010");
    }


    @Test
    void articlePriorityLimitsIncidentsOnlyWhenACoveringArticleIsInThePrompt() {
        AppSettings.Knowledge kc = new AppSettings.Knowledge();
        AppSettings.Incidents ic = new AppSettings.Incidents();
        var covered = new IncidentSearchResult.Coverage(true, true, "KB1", 0.9, 0.5);
        var notCovered = new IncidentSearchResult.Coverage(true, false, "KB1", 0.2, 0.5);
        var inPrompt = new ResolutionService.ArticleContext("[KB1] ...", List.of("KB1"));
        var notInPrompt = new ResolutionService.ArticleContext("", List.of());

        assertThat(kc.priority).isEqualTo(AppSettings.ArticlePriority.ARTICLES_FIRST);
        assertThat(ResolutionService.priority(kc, ic, covered, inPrompt)).isEqualTo(new ResolutionService.Priority(true, 1));
        // Nothing documented, or the article didn't reach the prompt: incidents go in as usual.
        assertThat(ResolutionService.priority(kc, ic, notCovered, inPrompt)).isEqualTo(new ResolutionService.Priority(false, 4));
        assertThat(ResolutionService.priority(kc, ic, covered, notInPrompt)).isEqualTo(new ResolutionService.Priority(false, 4));

        kc.priority = AppSettings.ArticlePriority.ARTICLES_ONLY;
        assertThat(ResolutionService.priority(kc, ic, covered, inPrompt)).isEqualTo(new ResolutionService.Priority(true, 0));
        kc.priority = AppSettings.ArticlePriority.BALANCED;
        assertThat(ResolutionService.priority(kc, ic, covered, inPrompt)).isEqualTo(new ResolutionService.Priority(false, 4));
    }

    @Test
    void heldBackIncidentsAreReportedButLeftOutOfThePrompt() {
        AppSettings.Incidents ic = new AppSettings.Incidents();
        List<IncidentSearchResult.Hit> hits = List.of(hit("INC1", "Install GP.", null, 10),
                hit("INC2", "Check the portal address.", null, 20), hit("INC3", "Restart the laptop.", null, 30));

        ResolutionService.Context one = ResolutionService.buildContext(hits, "vpn", ic, null, "KB1", 1);
        assertThat(one.used()).containsExactly("INC1");
        assertThat(ResolutionService.heldBack(hits, one, ic)).containsExactly("INC2", "INC3");

        ResolutionService.Context none = ResolutionService.buildContext(hits, "vpn", ic, null, "KB1", 0);
        assertThat(none.used()).isEmpty();
        assertThat(none.text()).isEmpty();
        assertThat(ResolutionService.heldBack(hits, none, ic)).containsExactly("INC1", "INC2", "INC3");
    }


    @Test
    void resolvesATicketThatHasNoAssignmentGroup() {
        Ticket t = tickets.create(new TicketService.NewTicket("Monitor flickers", null, "IT", null, null, null));
        assertThat(t.assignmentGroup()).isNull();
        Ticket done = tickets.resolve(t.number(), new TicketService.Resolution("1. Update the dock firmware.", null));
        assertThat(done.state()).isEqualTo(Ticket.State.RESOLVED);
        assertThat(done.assignmentGroup()).isNull();
        assertThat(tickets.resolve(t.number(), new TicketService.Resolution("1. Update it.", "  ")).assignmentGroup()).isNull();
        assertThat(tickets.resolve(t.number(), new TicketService.Resolution("1. Update it.", "EUC")).assignmentGroup()).isEqualTo("EUC");
    }


    // ---- Change events -------------------------------------------------------------------------------------------

    private static ChangeService.Input change(String date, String title, String product, String location, String... terms) {
        return new ChangeService.Input(date, title, null, product, location, List.of(terms));
    }

    @Test
    void aChangeAppliesOnlyToMatchingRecordsFromBeforeIt() {
        ChangeEvent vpn = ChangeService.build("1", change("2026-03-01", "AnyConnect retired", "VPN", null), NOW, null);
        Instant before = Instant.parse("2026-02-01T00:00:00Z");
        Instant after = Instant.parse("2026-04-01T00:00:00Z");
        assertThat(vpn.outdates(before, " vpn ", "London", "x")).isTrue();
        assertThat(vpn.outdates(after, "VPN", "London", "x")).isFalse();
        assertThat(vpn.outdates(before, "Printing", null, "x")).isFalse();
        assertThat(vpn.outdates(before, null, null, "x")).isFalse();

        ChangeEvent london = ChangeService.build("2", change("2026-03-01", "London printers", "Printing", "London"), NOW, null);
        assertThat(london.outdates(before, "Printing", "london", "x")).isTrue();
        assertThat(london.outdates(before, "Printing", "New York", "x")).isFalse();
        assertThat(london.outdates(before, "Printing", null, "x")).isFalse();

        // Terms alone can cross products, like a payroll provider every HR ticket mentions.
        ChangeEvent adp = ChangeService.build("3", change("2025-01-01", "ADP to Workday", null, null, "ADP", "iPay"), NOW, null);
        assertThat(adp.outdates(Instant.parse("2024-01-01T00:00:00Z"), "Benefits", null, "Log in to adp portal")).isTrue();
        assertThat(adp.outdates(Instant.parse("2024-01-01T00:00:00Z"), "Payroll", null, "Use Workday")).isFalse();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ChangeService.build("4", change("2026-01-01", "Anything", null, null), NOW, null))
                .hasMessageContaining("product or some terms");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ChangeService.build("5", change("soon", "x", "VPN", null), NOW, null))
                .hasMessageContaining("date");
    }

    @Test
    void aChangeDemotesARecentFixThatTimeDecayWouldKeep() {
        // Three weeks old and the better text match. The newer fix is only two days younger, so recency alone keeps
        // the old one on top; the change between them is what tells them apart.
        index.upsert(List.of(
                resolved("INC0000001", Ticket.Category.IT, "VPN not connecting from home",
                        "VPN client fails to connect from home, VPN gateway unreachable", "Reinstall AnyConnect", 21, "VPN", null),
                resolved("INC0000002", Ticket.Category.IT, "Remote access broken",
                        "Cannot work from home", "Install GlobalProtect", 19, "VPN", null)));
        assertThat(vpnQuery().hits()).extracting(IncidentSearchResult.Hit::number).containsExactly("INC0000001", "INC0000002");

        changes.create(change(NOW.minus(Duration.ofDays(20)).toString(), "AnyConnect retired", "VPN", null), "Priya");
        IncidentSearchResult r = vpnQuery();
        assertThat(r.hits()).extracting(IncidentSearchResult.Hit::number).containsExactly("INC0000002", "INC0000001");
        IncidentSearchResult.Hit old = r.hits().get(1);
        assertThat(old.change().title()).isEqualTo("AnyConnect retired");
        assertThat(r.hits().get(0).change()).isNull();
        assertThat(r.trace()).anyMatch(st -> st.name().equals("Change-aware") && st.detail().contains("1 incidents resolved before one"));

        // In the prompt it is labeled with the change and superseded by the current fix, though it's only 21 days old.
        AppSettings.Incidents ic = new AppSettings.Incidents();
        ResolutionService.Context c = ResolutionService.buildContext(r.hits(), "vpn", ic, null);
        assertThat(c.supersededBy()).containsEntry("INC0000001", "INC0000002");
        // A weakly relevant current fix is enough to replace one a change made obsolete, though not one that is
        // merely old.
        IncidentSearchResult.Hit weakCurrent = withRelevance(r.hits().get(0), 0.1);
        IncidentSearchResult.Hit merelyOld = withRelevance(hit("INC0000003", "Old fix", null, 900), 0.9);
        ResolutionService.Context weak = ResolutionService.buildContext(List.of(old, weakCurrent, merelyOld), "vpn", ic, null);
        assertThat(weak.supersededBy()).containsOnlyKeys("INC0000001");
        assertThat(weak.used()).containsExactly("INC0000002", "INC0000003");
        ResolutionService.Context only = ResolutionService.buildContext(List.of(old), "vpn", ic, null);
        assertThat(only.text()).contains("OUTDATED: resolved before the change \"AnyConnect retired\"");

        AppSettings s = settings.get();
        s.incidents.changeAwareEnabled = false;
        settings.update(s);
        assertThat(vpnQuery().hits().get(0).number()).isEqualTo("INC0000001");
        assertThat(vpnQuery().hits()).allMatch(h -> h.change() == null);
    }

    private static IncidentSearchResult.Hit withRelevance(IncidentSearchResult.Hit h, double relevance) {
        return new IncidentSearchResult.Hit(h.rank(), h.relevanceRank(), h.number(), h.category(), h.shortDescription(),
                h.description(), h.resolution(), h.assignmentGroup(), h.product(), h.location(), h.openedAt(),
                h.resolvedAt(), h.ageDays(), h.keywordRank(), h.vectorRank(), h.vectorScore(), h.matchedQueries(),
                h.expansionMatch(), h.fusedScore(), h.rerankScore(), relevance, h.metadataMatch(), h.recency(),
                h.score(), h.change());
    }

    @Test
    void articlesUpdatedBeforeAChangeAreFlaggedNotDemoted() {
        kb.upsert(List.of(article("KB0000001", Article.State.PUBLISHED, true, "VPN won't connect", "1. Reinstall AnyConnect.", null)));
        changes.create(change(NOW.minus(Duration.ofDays(5)).toString(), "AnyConnect retired", "VPN", null), "Priya");
        IncidentSearchResult r = vpnQuery();
        assertThat(r.articles().get(0).change().title()).isEqualTo("AnyConnect retired");
        assertThat(r.articles().get(0).score()).isGreaterThan(0.5);
        assertThat(changes.staleArticles()).extracting(ChangeService.StaleArticle::number).containsExactly("KB0000001");
        assertThat(ResolutionService.buildArticleContext(r.articles(), new AppSettings.Incidents(), new AppSettings.Knowledge()).text())
                .contains("last updated before the change \"AnyConnect retired\"");
    }

    @Test
    void changesPersistAndTheSampleLinesUpWithTheSampleTickets() throws Exception {
        ChangeEvent c = changes.create(change("2026-01-05", " Duo  replaced ", "MFA", null, "Duo", "duo", " "), "Priya");
        assertThat(c.title()).isEqualTo("Duo replaced");
        assertThat(c.terms()).containsExactly("Duo");
        assertThat(new ChangeService(settings, index, kb).all()).containsExactly(c);
        changes.delete(c.id());
        assertThat(changes.all()).isEmpty();

        tickets.importSample(true);
        knowledge.importSample();
        ChangeService.ImportReport r = changes.importSample();
        assertThat(r.errors()).isEmpty();
        assertThat(r.imported()).isEqualTo(13);
        // Every sample change outdates some old fix, never one from after it, and leaves the published articles current.
        assertThat(changes.listWithImpact()).allMatch(l -> l.incidents() > 0);
        assertThat(changes.staleArticles()).isEmpty();
        assertThat(changes.all()).noneMatch(ch -> ch.outdates(index.get("INC0010003")) || ch.outdates(index.get("HRC0010002"))
                || ch.outdates(index.get("INC0010070")));
        assertThat(changes.all()).anyMatch(ch -> ch.outdates(index.get("INC0010001")));
        assertThat(changes.all()).anyMatch(ch -> ch.outdates(index.get("HRC0010001")));
    }


    // ---- Personal data ------------------------------------------------------------------------------------------

    @Test
    void searchMasksPersonalDataButTheTicketKeepsIt() {
        index.upsert(List.of(resolved("HRC0000001", Ticket.Category.HR, "Employment letter for Chloe Martin",
                "Landlord needs proof. Call me on +44 20 7946 0958.",
                "Letter confirms a base salary of $92,000. Questions to payroll@acme.example.", 10)));
        IncidentSearchResult r = query("Employment verification letter", "landlord needs proof", "HR", null);
        IncidentSearchResult.Hit h = r.hits().get(0);
        assertThat(h.shortDescription()).isEqualTo("Employment letter for [PERSON]");
        assertThat(h.description()).isEqualTo("Landlord needs proof. Call me on [PHONE].");
        // The payroll mailbox is on the default allow-list, so it survives in the steps.
        assertThat(h.resolution()).isEqualTo("Letter confirms a base salary of [SALARY]. Questions to payroll@acme.example.");
        assertThat(r.trace()).anyMatch(st -> st.name().equals("PII redaction") && st.results() == 3
                && st.detail().contains("1 salary"));
        assertThat(index.get("HRC0000001").description()).contains("+44 20 7946 0958");

        AppSettings s = settings.get();
        s.privacy.enabled = false;
        settings.update(s);
        assertThat(query("Employment verification letter", "landlord needs proof", "HR", null).hits().get(0).description())
                .contains("+44 20 7946 0958");
    }

    @Test
    void draftsLeaveTheTicketsPersonalDataOut() {
        Ticket t = tickets.create(new TicketService.NewTicket("Badge broken for Alex Johnson",
                "Employee ID E1042, call +1 212 555 0147", "IT", "sam", null, null));
        ollama.draftFailure = new OllamaClient.UnavailableException("down", null);
        Article a = knowledge.draft(new KnowledgeService.DraftRequest(t.number(), null, null, null, null, null, null)).article();
        assertThat(a.title()).isEqualTo("Badge broken for [PERSON]");
        assertThat(a.symptoms()).isEqualTo("Employee ID [EMPLOYEE ID], call [PHONE]");
        assertThat(search.maskExcept("Alex Johnson, call +1 212 555 0147 or Chloe Martin", "my number is +1 212 555 0147",
                List.of("Alex Johnson"))).isEqualTo("Alex Johnson, call +1 212 555 0147 or [PERSON]");
    }


    // ---- Restricted cases ---------------------------------------------------------------------------------------

    private static Viewer person(String id, boolean staff, String... groups) {
        return new Viewer(id, staff ? "staff" : "employee",
                java.util.Arrays.stream(groups).map(LuceneStore::key).collect(java.util.stream.Collectors.toSet()), false);
    }

    @Test
    void theRulesRestrictExactlyTheSensitiveSampleCases() {
        TicketService guarded = new TicketService(index, new AccessPolicy(settings));
        guarded.importSample(true);
        Map<String, List<String>> restricted = new java.util.TreeMap<>();
        index.all().stream().filter(t -> t.access().restricted()).forEach(t -> restricted.put(t.number(), t.access().groups()));
        assertThat(restricted).containsExactly(
                Map.entry("HRC0010011", List.of("HR Operations", "Benefits")),
                Map.entry("HRC0010012", List.of("HR Operations")),
                Map.entry("HRC0010013", List.of("Payroll")));
        assertThat(index.get("HRC0010011").access().reasons()).containsExactly("Medical and health");
        // Whole words only, and only in the rule's categories.
        assertThat(AccessPolicy.matches("accessibility review", "disability")).isFalse();
        assertThat(AccessPolicy.matches("my doctor's note", "doctor's note")).isTrue();
        Ticket itTicket = new Ticket("INC1", Ticket.Category.IT, Ticket.State.NEW, "Medical device driver crash", null,
                null, null, null, null, null, NOW, null, null, null, null, null);
        assertThat(AccessPolicy.classify(itTicket, settings.get().access).restricted()).isFalse();
    }

    @Test
    void searchNeverRetrievesCasesTheViewerCannotSee() {
        new TicketService(index, new AccessPolicy(settings)).importSample(true);
        IncidentQuery q = new IncidentQuery("Time off for surgery", "I need medical leave for an operation", "HR",
                false, false, null, null, 20, null, null, null, null);
        java.util.function.Function<Viewer, List<String>> found = v -> search.search(q, v).hits().stream()
                .map(IncidentSearchResult.Hit::number).toList();

        assertThat(found.apply(Viewer.PUBLIC)).doesNotContain("HRC0010011", "HRC0010012", "HRC0010013").isNotEmpty();
        assertThat(found.apply(person("E2010", false))).doesNotContain("HRC0010011");
        // HR Operations sees the medical and conduct cases, Payroll only the pay one, the IT admin none of them.
        assertThat(found.apply(person("E1200", true, "HR Operations", "Benefits"))).contains("HRC0010011");
        assertThat(found.apply(person("E1201", true, "Payroll"))).doesNotContain("HRC0010011", "HRC0010012");
        assertThat(found.apply(person("E1100", true, "Service Desk", "Identity & Access"))).doesNotContain("HRC0010011");
        assertThat(search.search(q, person("E1200", true, "HR Operations")).trace())
                .anyMatch(st -> st.name().equals("Access filter") && st.detail().startsWith("searching as staff"));

        // Switched off, everyone sees everything again.
        AppSettings s = settings.get();
        s.access.enabled = false;
        settings.update(s);
        assertThat(found.apply(Viewer.PUBLIC)).contains("HRC0010011");
    }

    @Test
    void requestersSeeTheirOwnRestrictedTicketAndListsHideTheRest() {
        TicketService guarded = new TicketService(index, new AccessPolicy(settings));
        Ticket mine = guarded.create(new TicketService.NewTicket("Harassment by my team lead", "It happens in every meeting",
                "HR", null, null, null), "E2011", "Maya Singh");
        assertThat(mine.access().restricted()).isTrue();
        Viewer maya = person("E2011", false);
        assertThat(maya.canSee(mine)).isTrue();
        assertThat(person("E2012", false).canSee(mine)).isFalse();
        assertThat(person("E1101", true, "Service Desk").canSee(mine)).isFalse();
        assertThat(index.list(new IncidentIndex.Filter(null, null, null, null, person("E1101", true, "Service Desk")), 0, 50)
                .tickets()).noneMatch(t -> t.number().equals(mine.number()));
        assertThat(index.list(new IncidentIndex.Filter(null, null, null, null, person("E1200", true, "HR Operations")), 0, 50)
                .tickets()).anyMatch(t -> t.number().equals(mine.number()));
        // Assigned to someone outside the groups, that one person can see it.
        Ticket assigned = guarded.assign(mine.number(), Ticket.State.IN_PROGRESS, "HR Operations", "E1101");
        assertThat(person("E1101", true, "Service Desk").canSee(assigned)).isTrue();
    }

    @Test
    void aPersonsChoiceOutlastsTheRules() {
        TicketService guarded = new TicketService(index, new AccessPolicy(settings));
        Ticket t = guarded.create(new TicketService.NewTicket("Printer jam", "Paper stuck", "IT", null, null, null), "E2010", "Alex");
        assertThat(t.access().restricted()).isFalse();
        Ticket shared = guarded.setAccess(t.number(), true, List.of(" Service Desk ", ""), "Priya Raman");
        assertThat(shared.access()).isEqualTo(new Ticket.Access(true, List.of("Service Desk"), List.of("Set by Priya Raman"), true));
        assertThat(guarded.reapplyAccess()).isEqualTo(1);
        assertThat(index.get(t.number()).access().restricted()).isTrue();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> guarded.setAccess(t.number(), true, List.of(), "x"))
                .hasMessageContaining("at least one group");

        // New rules reach existing tickets only when applied.
        guarded.create(new TicketService.NewTicket("Badge photo update", "New photo for my badge", "HR", null, null, null), "E2010", "Alex");
        AppSettings s = settings.get();
        s.access.rules.get(0).phrases.add("badge photo");
        settings.update(s);
        assertThat(guarded.reapplyAccess()).isEqualTo(2);
    }
}
