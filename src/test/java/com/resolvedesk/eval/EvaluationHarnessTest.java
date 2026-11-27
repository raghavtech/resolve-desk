package com.resolvedesk.eval;

import com.resolvedesk.config.SettingsService;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.rerank.CrossEncoderReranker;
import com.resolvedesk.rerank.RerankerModels;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The whole harness over the real sample corpus, real Lucene and the real golden set. Only Ollama is faked: word
 * hashes stand in for embeddings, and the "model" answers by copying the first source in its prompt.
 */
class EvaluationHarnessTest {
    @TempDir Path temp;

    static class FakeOllama extends OllamaClient {
        final List<String> judged = new ArrayList<>();

        FakeOllama(SettingsService s) {
            super(s);
        }

        @Override
        public String version() {
            return "test";
        }

        @Override
        public List<float[]> embed(String model, List<String> inputs, int numCtx) {
            List<float[]> out = new ArrayList<>();
            for (String text : inputs) {
                float[] v = new float[64];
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
            if (system.equals(EvaluationService.JUDGE_SYSTEM)) {
                judged.add(user);
                return "{\"score\": 4, \"reason\": \"Close to the reference.\"}";
            }
            return "{\"queries\": [], \"expansions\": []}";
        }

        private static final Pattern FIRST_SOURCE = Pattern.compile("\\[([A-Z]{2,4}\\d{4,})][^\\n]*\\n((?:.+\\n?){1,6})");

        @Override
        public ChatStats chatStream(String system, String user, Consumer<String> onToken, BooleanSupplier cancelled) {
            Matcher m = FIRST_SOURCE.matcher(user);
            onToken.accept(m.find() ? "Likely cause below.\n1. " + m.group(2).trim() + " [" + m.group(1) + "]" : "Nothing found.");
            return null;
        }
    }

    private EvaluationService service(SettingsService settings, FakeOllama ollama) throws java.io.IOException {
        return new EvaluationService(settings, ollama, new CrossEncoderReranker(new RerankerModels(settings)),
                new com.resolvedesk.privacy.PiiRedactor(new com.resolvedesk.org.Directory(settings)));
    }

    @Test
    void measuresRetrievalContextAndAnswersAndShowsWhatEachStageIsWorth() throws Exception {
        SettingsService settings = new SettingsService(temp.toString());
        FakeOllama ollama = new FakeOllama(settings);
        EvalReport r = service(settings, ollama).run(GoldenSet.load(), EvalRequest.defaults());

        assertThat(r.cases()).hasSize(GoldenSet.load().cases().size());
        var m = r.baseline().metrics();
        assertThat(m).containsKeys("incidents.recall@5", "incidents.ndcg@5", "articles.mrr", "context.recall",
                "answer.citationValid", "answer.judge");
        // Keyword search and hash vectors still find most fixes in the sample corpus.
        assertThat(m.get("incidents.recall@5")).isGreaterThan(0.6);
        assertThat(m.get("articles.unusableLeak")).isZero();
        assertThat(m.get("answer.citationValid")).isEqualTo(1.0);
        assertThat(m.get("answer.judge")).isEqualTo(4.0);
        assertThat(ollama.judged).allMatch(p -> p.contains("<reference>"));

        // Reranking can't run without the model, so its ablation is skipped and the report says why.
        assertThat(r.warnings()).anyMatch(w -> w.contains("isn't downloaded"));
        EvalReport.Variant rerank = variant(r, "rerank");
        assertThat(rerank.skipped()).isTrue();

        // The ablations measure what the design claims: change events push outdated fixes out of the top results,
        // compression shortens the prompt, and article priority keeps loosely related incidents out of it.
        assertThat(variant(r, "changes").label()).isEqualTo("Without change awareness");
        assertThat(variant(r, "changes").delta().get("incidents.stale@5")).isPositive();
        assertThat(variant(r, "compression").delta().get("context.chars")).isPositive();
        assertThat(variant(r, "articlePriority").delta().get("context.precision")).isNegative();
        assertThat(variant(r, "supersede").skipped()).isFalse();
        // Seeded personal details never leave search; with masking off, they do.
        assertThat(m.get("privacy.leak")).isZero();
        assertThat(variant(r, "privacy").delta().get("privacy.leak")).isPositive();
        // Restricted HR cases never reach an ordinary employee; with the access filter off, they do.
        assertThat(m.get("access.leak")).isZero();
        assertThat(variant(r, "access").delta().get("access.leak")).isPositive();

        EvalReport.CaseResult vpn = r.cases().stream().filter(c -> c.id().equals("vpn-home")).findFirst().orElseThrow();
        assertThat(vpn.documented()).isTrue();
        assertThat(vpn.answer().cited()).isNotEmpty();
        assertThat(r.setup().stages()).containsEntry("recency", "on");

        String md = ReportFormatter.markdown(r);
        assertThat(md).contains("## Baseline", "## Ablations", "Without recency ranking", "vpn-home");
    }

    @Test
    void retrievalOnlyRunsSkipAnswersAndAblations() throws Exception {
        SettingsService settings = new SettingsService(temp.toString());
        FakeOllama ollama = new FakeOllama(settings);
        EvalReport r = service(settings, ollama).run(GoldenSet.load().only(List.of("vpn-home", "negative-dental")),
                new EvalRequest(false, false, null, null, 3, 2, null, null));
        assertThat(r.cases()).extracting(EvalReport.CaseResult::id).containsExactly("vpn-home", "negative-dental");
        assertThat(r.ablations()).isEmpty();
        assertThat(r.baseline().metrics()).containsKey("incidents.recall@3").doesNotContainKey("answer.judge");
        assertThat(r.cases()).allMatch(c -> c.answer() == null);
        assertThat(ollama.judged).isEmpty();
        // The negative case has nothing to recall, so it doesn't drag the average down.
        assertThat(r.cases().get(1).metrics().get("incidents.recall@3")).isNull();
    }

    @Test
    void backgroundRunsAreSavedAndUnknownCasesAreRejected() throws Exception {
        SettingsService settings = new SettingsService(temp.toString());
        EvaluationService eval = service(settings, new FakeOllama(settings));
        assertThatThrownBy(() -> eval.start(new EvalRequest(false, false, null, null, null, null, List.of("nope"), null)))
                .hasMessageContaining("nope");

        eval.start(new EvalRequest(false, false, null, null, null, null, List.of("printer-jobs"), null));
        for (int i = 0; i < 600 && eval.status().running(); i++) {
            Thread.sleep(50);
        }
        assertThat(eval.status().error()).isNull();
        assertThat(eval.status().reportId()).isNotNull();
        assertThat(eval.reports()).containsExactly(eval.status().reportId());
        assertThat(Files.exists(temp.resolve("eval").resolve(eval.status().reportId() + ".json"))).isTrue();

        // A restart picks the saved report up again.
        EvaluationService again = service(settings, new FakeOllama(settings));
        assertThat(again.latest().id()).isEqualTo(eval.status().reportId());
        assertThat(again.report(eval.status().reportId()).cases()).hasSize(1);
        assertThat(again.report("../../etc/passwd")).isNull();
    }

    private static EvalReport.Variant variant(EvalReport r, String stage) {
        return r.ablations().stream().filter(v -> stage.equals(v.stage())).findFirst().orElseThrow();
    }
}
