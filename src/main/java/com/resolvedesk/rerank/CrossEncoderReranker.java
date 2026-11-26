package com.resolvedesk.rerank;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.djl.util.PairList;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.resolvedesk.config.AppSettings;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Runs a cross-encoder in-process with ONNX Runtime. Ollama has no rerank API, so this can't go through it. */
@Component
public class CrossEncoderReranker {
    static {
        // DJL's tokenizer otherwise probes the EC2 metadata service and pings an S3 telemetry URL.
        System.setProperty("OPT_OUT_TRACKING", "true");
        System.setProperty("ai.djl.offline", "true");
    }

    private final RerankerModels models;
    private OrtSession session;
    private HuggingFaceTokenizer tokenizer;
    private String loadedKey;

    public CrossEncoderReranker(RerankerModels models) {
        this.models = models;
    }

    public boolean available(AppSettings.Rerank cfg) {
        return models.installed(cfg);
    }

    /** Returns one relevance score in [0, 1] per passage, in input order. */
    public synchronized float[] score(String query, List<String> passages, AppSettings.Rerank cfg) throws OrtException, IOException {
        ensureLoaded(cfg);
        float[] scores = new float[passages.size()];
        for (int from = 0; from < passages.size(); from += cfg.batchSize) {
            int to = Math.min(from + cfg.batchSize, passages.size());
            float[] batch = scoreBatch(query, passages.subList(from, to));
            System.arraycopy(batch, 0, scores, from, batch.length);
        }
        return scores;
    }

    private float[] scoreBatch(String query, List<String> passages) throws OrtException {
        PairList<String, String> pairs = new PairList<>();
        for (String p : passages) {
            pairs.add(query, p);
        }
        Encoding[] encodings = tokenizer.batchEncode(pairs);
        int rows = encodings.length;
        int width = 0;
        for (Encoding e : encodings) {
            width = Math.max(width, e.getIds().length);
        }
        long[][] ids = new long[rows][width];
        long[][] mask = new long[rows][width];
        long[][] types = new long[rows][width];
        for (int r = 0; r < rows; r++) {
            copy(encodings[r].getIds(), ids[r]);
            copy(encodings[r].getAttentionMask(), mask[r]);
            copy(encodings[r].getTypeIds(), types[r]);
        }

        OrtEnvironment env = OrtEnvironment.getEnvironment();
        List<OnnxTensor> tensors = new ArrayList<>();
        try {
            Map<String, OnnxTensor> inputs = new HashMap<>();
            for (String name : session.getInputNames()) {
                long[][] data = switch (name) {
                    case "input_ids" -> ids;
                    case "attention_mask" -> mask;
                    case "token_type_ids" -> types;
                    default -> throw new IllegalStateException("Unsupported reranker input: " + name);
                };
                OnnxTensor t = OnnxTensor.createTensor(env, data);
                tensors.add(t);
                inputs.put(name, t);
            }
            try (OrtSession.Result result = session.run(inputs)) {
                float[][] logits = (float[][]) result.get(0).getValue();
                float[] out = new float[rows];
                for (int r = 0; r < rows; r++) {
                    // Models emit either one relevance logit or a [not relevant, relevant] pair.
                    out[r] = sigmoid(logits[r][logits[r].length - 1]);
                }
                return out;
            }
        } finally {
            tensors.forEach(OnnxTensor::close);
        }
    }

    private void ensureLoaded(AppSettings.Rerank cfg) throws OrtException, IOException {
        String key = cfg.huggingFaceRepo + "|" + cfg.onnxFile + "|" + cfg.maxTokens + "|" + cfg.threads;
        if (key.equals(loadedKey)) {
            return;
        }
        close();
        OrtSession.SessionOptions options = new OrtSession.SessionOptions();
        options.setIntraOpNumThreads(cfg.threads);
        session = OrtEnvironment.getEnvironment().createSession(models.onnxPath(cfg).toString(), options);
        tokenizer = HuggingFaceTokenizer.builder()
                .optTokenizerPath(models.tokenizerPath(cfg))
                .optMaxLength(cfg.maxTokens)
                .optTruncateSecondOnly()
                .optPadding(false)
                .build();
        loadedKey = key;
    }

    private static void copy(long[] from, long[] to) {
        System.arraycopy(from, 0, to, 0, from.length);
    }

    private static float sigmoid(float x) {
        return (float) (1 / (1 + Math.exp(-x)));
    }

    @PreDestroy
    public synchronized void close() throws OrtException {
        if (session != null) {
            session.close();
            session = null;
        }
        if (tokenizer != null) {
            tokenizer.close();
            tokenizer = null;
        }
        loadedKey = null;
    }
}
