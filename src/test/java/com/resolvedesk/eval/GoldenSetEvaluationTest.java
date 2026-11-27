package com.resolvedesk.eval;

import com.resolvedesk.config.SettingsService;
import com.resolvedesk.ollama.OllamaClient;
import com.resolvedesk.rerank.CrossEncoderReranker;
import com.resolvedesk.rerank.RerankerModels;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The golden-set evaluation against the real models. Excluded from the normal build; run it with
 * {@code mvn test -Peval -DskipFrontend}. It reads settings and the reranker model from the data folder but never
 * writes to it: the corpus is built in a temporary sandbox.
 */
@Tag("eval")
class GoldenSetEvaluationTest {
    @Test
    void goldenSet() throws Exception {
        String dataDir = System.getProperty("eval.dataDir", System.getProperty("user.home") + "/.resolvedesk")
                .replaceFirst("^~", System.getProperty("user.home"));
        SettingsService settings = new SettingsService(dataDir);
        OllamaClient ollama = new OllamaClient(settings);
        EvaluationService eval = new EvaluationService(settings, ollama,
                new CrossEncoderReranker(new RerankerModels(settings)),
                new com.resolvedesk.privacy.PiiRedactor(new com.resolvedesk.org.Directory(settings)));

        String cases = System.getProperty("eval.cases", "");
        EvalRequest req = new EvalRequest(bool("eval.ablations"), bool("eval.answers"), bool("eval.judge"),
                bool("eval.answerAblations"), integer("eval.kIncidents"), integer("eval.kArticles"),
                cases.isBlank() ? null : Arrays.stream(cases.split(",")).map(String::trim).toList(),
                System.getProperty("eval.judgeModel"));
        EvalReport r = eval.run(GoldenSet.load().only(req.caseIds()), req);

        Path out = Path.of("target", "eval");
        Files.createDirectories(out);
        String md = ReportFormatter.markdown(r);
        Files.writeString(out.resolve("report.md"), md);
        Files.writeString(out.resolve("report.json"), JsonMapper.builder().build().writerWithDefaultPrettyPrinter()
                .writeValueAsString(r));
        System.out.println(md);

        // Optional floors, such as -Deval.min.incidents.ndcg@5=0.8. "Lower is better" metrics use eval.max.
        List<String> failures = new ArrayList<>();
        for (Map.Entry<String, Double> e : r.baseline().metrics().entrySet()) {
            String min = System.getProperty("eval.min." + e.getKey());
            String max = System.getProperty("eval.max." + e.getKey());
            if (e.getValue() == null) {
                continue;
            }
            if (min != null && e.getValue() < Double.parseDouble(min)) {
                failures.add(e.getKey() + " = " + e.getValue() + ", below " + min);
            }
            if (max != null && e.getValue() > Double.parseDouble(max)) {
                failures.add(e.getKey() + " = " + e.getValue() + ", above " + max);
            }
        }
        assertThat(failures).as("Metrics outside their limits").isEmpty();
        assertThat(r.baseline().metrics().get("articles.unusableLeak")).as("Unusable articles retrieved").isZero();
    }

    private static Boolean bool(String key) {
        String v = System.getProperty(key);
        return v == null || v.isBlank() ? null : Boolean.parseBoolean(v);
    }

    private static Integer integer(String key) {
        String v = System.getProperty(key);
        return v == null || v.isBlank() ? null : Integer.parseInt(v);
    }
}
