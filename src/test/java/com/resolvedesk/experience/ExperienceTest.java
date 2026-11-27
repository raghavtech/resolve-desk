package com.resolvedesk.experience;

import com.resolvedesk.agent.AgentRunStore;
import com.resolvedesk.config.AppSettings;
import com.resolvedesk.config.SettingsService;
import com.resolvedesk.incident.ChangeService;
import com.resolvedesk.incident.IncidentIndex;
import com.resolvedesk.incident.KnowledgeIndex;
import com.resolvedesk.incident.Ticket;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.org.Directory;
import com.resolvedesk.privacy.PiiRedactor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExperienceTest {
    @TempDir
    Path temp;

    SettingsService settings;
    IncidentIndex index;
    ChangeService changes;
    ExperienceService experience;
    TopicOllama ollama;
    final Instant now = Instant.now();

    /**
     * Embeds by topic: each topic word owns one axis, plus a little bag-of-words noise, so tickets about the same
     * problem land close together and different problems land far apart, as with a real embedding model.
     */
    static class TopicOllama extends OllamaClient {
        static final List<String> TOPICS = List.of("vpn", "printer", "payslip", "mailbox", "macos");
        final AtomicInteger chats = new AtomicInteger();
        volatile String reply = """
                {"title": "VPN won't connect", "summary": "The old client is still installed.",
                 "steps": [{"type": "user", "text": "Install GlobalProtect from Company Portal."},
                           {"type": "staff", "text": "Remove the old VPN profile."}]}""";

        TopicOllama(SettingsService s) {
            super(s);
        }

        @Override
        public List<float[]> embed(String model, List<String> inputs, int numCtx) {
            List<float[]> out = new ArrayList<>();
            for (String text : inputs) {
                float[] v = new float[32];
                String lower = text.toLowerCase(Locale.ROOT);
                for (int i = 0; i < TOPICS.size(); i++) {
                    if (lower.contains(TOPICS.get(i))) {
                        v[i] += 4;
                    }
                }
                for (String w : lower.split("\\W+")) {
                    v[8 + Math.floorMod(w.hashCode(), 24)] += 0.15f;
                }
                out.add(v);
            }
            return out;
        }

        @Override
        protected String doChatJson(String model, String system, String user, int maxTokens) {
            chats.incrementAndGet();
            return user.contains("rint") ? """
                    {"title": "Print jobs stuck", "steps": [{"type": "staff", "text": "Clear the print queue."}]}""" : reply;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        settings = new SettingsService(temp.resolve("data").toString());
        AppSettings s = new AppSettings();
        s.playbooks.assistedMinSuccesses = 3;
        s.playbooks.reflexMinSuccesses = 4;
        s.playbooks.similarity = 0.8;
        settings.update(s);
        ollama = new TopicOllama(settings);
        index = new IncidentIndex(settings, ollama);
        KnowledgeIndex kb = new KnowledgeIndex(settings, ollama);
        changes = new ChangeService(settings, index, kb);
        Directory directory = new Directory(settings);
        experience = new ExperienceService(settings, index, new AgentRunStore(settings), new PiiRedactor(directory),
                changes, ollama);
        experience.setClock(() -> now);
    }

    private Ticket resolved(String number, String text, String resolution, int daysAgo) {
        Instant at = now.minus(Duration.ofDays(daysAgo));
        return new Ticket(number, Ticket.Category.IT, Ticket.State.RESOLVED, text, null, resolution, "Network", "VPN",
                null, null, at.minusSeconds(3600), at, null, null, "emp-" + number, "staff-1");
    }

    private void history() {
        index.upsert(List.of(
                resolved("INC1", "VPN keeps spinning on my new laptop", "Removed the old client, installed GlobalProtect.", 40),
                resolved("INC2", "VPN won't connect from home", "Installed GlobalProtect from Company Portal.", 30),
                resolved("INC3", "Cannot reach the VPN gateway", "Reinstalled GlobalProtect. Called alex@acme.example.", 20),
                resolved("INC4", "VPN stuck connecting after laptop refresh", "Installed GlobalProtect from Company Portal.", 15),
                resolved("INC5", "Printer on floor 3 not printing", "Cleared the print queue.", 25),
                resolved("INC6", "Printer jobs stuck", "Cleared the print queue and restarted the spooler.", 12),
                resolved("INC7", "VPN fails, medical leave paperwork can't upload", "Fixed.", 12)
                        .withAccess(new Ticket.Access(true, List.of("HR"), List.of("rule"), false))));
    }

    @Test
    void learnsPlaybooksFromHistoryWithoutRestrictedCasesOrPersonalDetails() {
        history();
        assertThat(experience.learnFromHistory()).isEqualTo(6);
        ExperienceService.Consolidation run = experience.consolidate();

        assertThat(run.created()).isEqualTo(2);
        ExperienceService.Overview o = experience.overview();
        Playbook vpn = o.playbooks().stream().filter(p -> p.lessonIds.size() == 4).findFirst().orElseThrow();
        assertThat(vpn.title).isEqualTo("VPN won't connect");
        assertThat(vpn.steps).extracting(Playbook.Step::type).containsExactly("USER", "STAFF");
        assertThat(vpn.successes).isEqualTo(4);
        assertThat(vpn.level).isEqualTo(Playbook.Level.REFLEX);
        assertThat(vpn.cues).contains("vpn");
        assertThat(o.playbooks()).filteredOn(p -> p.lessonIds.size() == 2).singleElement()
                .satisfies(p -> assertThat(p.level).isEqualTo(Playbook.Level.LEARNING));
        // The restricted case never became a lesson, and the email in a fix is masked.
        ExperienceService.Detail d = experience.detail(vpn.id);
        assertThat(d.lessons()).extracting(l -> l.ticket).doesNotContain("INC7");
        assertThat(d.lessons()).extracting(l -> l.resolution).noneMatch(r -> r.contains("alex@acme.example"));
        assertThat(ollama.chats.get()).isEqualTo(2);

        // Nothing new: consolidating again keeps the playbooks and writes no new steps.
        experience.consolidate();
        assertThat(experience.overview().playbooks()).extracting(p -> p.id).containsExactlyInAnyOrderElementsOf(
                o.playbooks().stream().map(p -> p.id).toList());
        assertThat(ollama.chats.get()).isEqualTo(2);
    }

    @Test
    void recognisesAFamiliarTicketAndSlowsDownForAnUnfamiliarOne() {
        history();
        experience.learnFromHistory();
        experience.consolidate();
        index.upsert(List.of(
                new Ticket("INC10", Ticket.Category.IT, Ticket.State.NEW, "VPN not connecting since this morning", null,
                        null, null, "VPN", null, null, now, null, null, null, "emp-10", null),
                new Ticket("INC11", Ticket.Category.IT, Ticket.State.NEW, "Mailbox full, cannot send", null,
                        null, null, "Email", null, null, now, null, null, null, "emp-11", null),
                new Ticket("INC12", Ticket.Category.IT, Ticket.State.NEW, "Printer jams on every page", null,
                        null, null, "Printing", null, null, now, null, null, null, "emp-12", null)));

        Recognition vpn = experience.recognise(index.get("INC10"));
        assertThat(vpn.path()).isEqualTo(Recognition.Path.REFLEX);
        assertThat(vpn.title()).isEqualTo("VPN won't connect");
        assertThat(vpn.checks()).allMatch(Recognition.Check::ok);
        // Acting on playbooks is on by default; off, the same recognition is only shadow evidence.
        assertThat(vpn.shadow()).isFalse();
        AppSettings off = settings.get();
        off.playbooks.act = false;
        settings.update(off);
        assertThat(experience.recognise(index.get("INC10")).shadow()).isTrue();

        Recognition mail = experience.recognise(index.get("INC11"));
        assertThat(mail.playbookId()).isNull();
        assertThat(mail.path()).isEqualTo(Recognition.Path.SLOW);

        Recognition printer = experience.recognise(index.get("INC12"));
        assertThat(printer.playbookId()).isNotNull();
        assertThat(printer.path()).isEqualTo(Recognition.Path.SLOW);
        assertThat(printer.reason()).contains("still learning");

        // The VPN ticket is fixed by the playbook's fix: shadow agreement counts it.
        index.upsert(List.of(index.get("INC10").withOutcome(Ticket.State.RESOLVED, "Installed GlobalProtect.", "Network",
                now.minus(Duration.ofDays(10)))));
        experience.resolved("INC10", false);
        experience.consolidate();
        ExperienceService.Shadow shadow = experience.overview().shadow();
        assertThat(shadow.recognitions()).isEqualTo(3);
        assertThat(shadow.wouldUse()).isEqualTo(1);
        assertThat(shadow.judged()).isEqualTo(1);
        assertThat(shadow.agreed()).isEqualTo(1);
    }

    @Test
    void reflexWaitsForApprovalWhenTheSettingIsOn() {
        AppSettings s = settings.get();
        s.playbooks.reflexRequiresApproval = true;
        settings.update(s);
        history();
        experience.learnFromHistory();
        experience.consolidate();
        Playbook vpn = experience.overview().playbooks().stream().filter(p -> p.successes == 4).findFirst().orElseThrow();
        assertThat(vpn.level).isEqualTo(Playbook.Level.ASSISTED);
        assertThat(vpn.readyForReflex).isTrue();

        assertThat(experience.approve(vpn.id, "Lead").level).isEqualTo(Playbook.Level.REFLEX);
        assertThat(experience.revokeApproval(vpn.id).level).isEqualTo(Playbook.Level.ASSISTED);
        assertThat(experience.retire(vpn.id, "Lead").level).isEqualTo(Playbook.Level.LEARNING);
        index.upsert(List.of(new Ticket("INC10", Ticket.Category.IT, Ticket.State.NEW, "VPN not connecting", null,
                null, null, "VPN", null, null, now, null, null, null, "emp-10", null)));
        assertThat(experience.recognise(index.get("INC10")).playbookId()).isNull();
    }

    @Test
    void aPersonsEditSurvivesConsolidationUntilReset() {
        history();
        experience.learnFromHistory();
        experience.consolidate();
        Playbook vpn = experience.overview().playbooks().stream().filter(p -> p.successes == 4).findFirst().orElseThrow();
        List<Playbook.Step> steps = List.of(new Playbook.Step("USER", "Install GlobalProtect from Company Portal."),
                new Playbook.Step("user", "Sign in to the portal gp.acme.example with Okta."));

        Playbook edited = experience.edit(vpn.id, new ExperienceService.Edit("VPN won't connect on a new laptop", "",
                steps, List.of()), "Sofia");
        assertThat(edited.editedBy).isEqualTo("Sofia");
        assertThat(edited.steps).extracting(Playbook.Step::type).containsExactly("USER", "USER");

        // A new confirmed fix would normally rewrite the steps; the person's version stays, the record still updates.
        index.upsert(List.of(resolved("INC30", "VPN spins after laptop swap", "Installed GlobalProtect.", 1)));
        experience.resolved("INC30", true);
        experience.consolidate();
        Playbook after = experience.playbook(vpn.id);
        assertThat(after.successes).isEqualTo(5);
        assertThat(after.title).isEqualTo("VPN won't connect on a new laptop");
        assertThat(after.steps).isEqualTo(edited.steps);

        // Personal details, unknown actions and empty steps are refused.
        assertThatThrownBy(() -> experience.edit(vpn.id, new ExperienceService.Edit("VPN", "", List.of(
                new Playbook.Step("USER", "Email sofia.garcia@acme.example for the installer.")), List.of()), "Sofia"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("personal details");
        assertThatThrownBy(() -> experience.edit(vpn.id, new ExperienceService.Edit("VPN", "", steps,
                List.of("grant_admin_rights")), "Sofia")).hasMessageContaining("isn't an action");
        assertThatThrownBy(() -> experience.edit(vpn.id, new ExperienceService.Edit("VPN", "", List.of(), List.of()), "Sofia"))
                .hasMessageContaining("at least one step");

        // Reset: the steps are written from the fixes again.
        experience.resetEdit(vpn.id);
        experience.consolidate();
        Playbook reset = experience.playbook(vpn.id);
        assertThat(reset.editedBy).isNull();
        assertThat(reset.title).isNotEqualTo("VPN won't connect on a new laptop");
    }

    @Test
    void reopensCountAgainstAPlaybookAndTwoInARowCostALevel() {
        history();
        experience.learnFromHistory();
        experience.consolidate();
        for (String n : List.of("INC20", "INC21")) {
            index.upsert(List.of(resolved(n, "VPN gateway unreachable again", "Installed GlobalProtect.", 1)));
            experience.resolved(n, false);
            experience.reopened(n);
        }
        experience.consolidate();
        Playbook vpn = experience.overview().playbooks().stream().filter(p -> p.successes == 4).findFirst().orElseThrow();
        assertThat(vpn.failures).isEqualTo(2);
        // 4 of 6 is 67%: below Assisted's 80% too, so it is back to learning.
        assertThat(vpn.level).isEqualTo(Playbook.Level.LEARNING);
    }

    @Test
    void aChangeEventSuspendsThePlaybooksItMakesObsolete() {
        history();
        experience.learnFromHistory();
        experience.consolidate();
        changes.create(new ChangeService.Input(now.minus(Duration.ofDays(5)).toString(), "VPN client replaced",
                "Zscaler replaces GlobalProtect", "VPN", null, List.of()), "Admin");
        ExperienceService.Consolidation run = experience.consolidate();

        assertThat(run.outdated()).isEqualTo(6);
        Playbook vpn = experience.overview().playbooks().stream().filter(p -> p.title.startsWith("VPN")).findFirst().orElseThrow();
        assertThat(vpn.status).isEqualTo(Playbook.Status.SUSPENDED);
        assertThat(vpn.statusReason).contains("VPN client replaced");
        assertThat(vpn.level).isEqualTo(Playbook.Level.LEARNING);
    }

    @Test
    void distilledStepsDropMaskedDetailsAndFallBackToTheLatestFix() {
        Distiller.Result r = Distiller.parse("""
                {"title": "Install software", "steps": [{"type": "user", "text": "[PERSON] asks to install it"},
                 {"type": "user", "text": "Install it from Company Portal"}, {"type": "staff", "text": "Approve admin rights"}]}""");
        assertThat(r.steps()).extracting(Playbook.Step::text).containsExactly("Install it from Company Portal", "Approve admin rights");
        assertThat(r.steps()).extracting(Playbook.Step::type).containsExactly("USER", "STAFF");
        assertThat(Distiller.parse("not json")).isNull();
        assertThat(Distiller.parse("{\"title\": \"x\", \"steps\": []}")).isNull();
    }

    /**
     * A playbook learned from two fixes, b and c, seeds the next consolidation. An older lesson a sits close to the
     * playbook's centre but far from b and c alone; it must join without pulling the centre away from them.
     */
    @Test
    void anExistingPlaybookKeepsItsCentreWhileLessonsAreAssigned() {
        float[] b = {1, 0, 0};
        float[] c = {0.5f, 0.866f, 0};
        float[] a = {0.675f, 0.39f, 0.626f};
        List<Lesson> lessons = new ArrayList<>();
        for (float[] v : List.of(a, b, c)) {
            Lesson l = new Lesson();
            l.vector = v;
            lessons.add(l);
        }
        List<ExperienceService.Group> groups = new ArrayList<>(List.of(
                new ExperienceService.Group("PB0001", ExperienceService.mean(List.of(b, c)))));
        ExperienceService.cluster(lessons, groups, 0.75);
        assertThat(groups).hasSize(1);
        assertThat(groups.get(0).members).hasSize(3);
    }
}
