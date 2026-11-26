package com.resolvedesk.incident;

import com.resolvedesk.config.AppSettings;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Context compression: only what helps the model write the fix goes into the prompt.
 * <ol>
 *   <li>Field pruning: each incident contributes its problem summary and resolution. The long description is left
 *       out, since the reranker already judged the match.</li>
 *   <li>Duplicate merging: incidents with nearly the same resolution become one entry that names all of them, so
 *       the prompt doesn't repeat a fix and the freed slot goes to a different one.</li>
 *   <li>Noise removal: work-log chatter such as "Called user, no answer" or "Closing ticket" is dropped.</li>
 *   <li>Extractive trimming: in long notes, each sentence is scored against the ticket by the cross-encoder, and
 *       only the relevant ones are kept, in their original order. Numbered steps are never dropped, because a
 *       procedure with a missing step is worse than a long one.</li>
 * </ol>
 */
final class ContextCompressor {
    private ContextCompressor() {}

    /** Scores sentences against the ticket, 0 to 1. Null when no reranker is available. */
    interface SentenceScorer {
        float[] score(String query, List<String> sentences) throws Exception;
    }

    record Entry(IncidentSearchResult.Hit hit, String resolution, List<String> sameFixAs) {}

    record Result(List<Entry> entries, int duplicatesMerged, int sentencesDropped) {}

    // A period ends a sentence only after a word or closing mark, so "1. Uninstall" stays one sentence.
    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[A-Za-z)\\]\"'][.!?])\\s+|\\s*\\n+\\s*");
    private static final Pattern STEP = Pattern.compile("^(\\d{1,2}[.)]|[-*•])\\s+.*", Pattern.DOTALL);
    private static final Pattern NOISE = Pattern.compile("(?i)^("
            + "hi|hello|hi team|thanks?( you)?( all| team)?|cheers"
            + "|closing( this| the)?( ticket| incident| case)?|ticket (closed|resolved)|issue (is )?resolved|resolved"
            + "|user (confirmed|verified|happy|ok)|customer (confirmed|happy)|confirmed (with|by) (the )?(user|customer)"
            + "|no further action( needed| required)?|please reopen if.*|let us know if.*"
            + "|(called|phoned|emailed|pinged|messaged) (the )?(user|customer|caller).*"
            + "|left (a )?voicemail.*|no answer|waiting (on|for) (the )?(user|customer).*|awaiting (user|customer).*"
            + "|(re)?assigned to .*|escalated to .*"
            + ")[.!]*$");

    /** Hits must already be past the relevance floor. */
    static Result compress(List<IncidentSearchResult.Hit> hits, String ticketText, AppSettings.Incidents cfg,
                           SentenceScorer scorer) {
        return compress(hits, ticketText, cfg, scorer, cfg.contextIncidents);
    }

    static Result compress(List<IncidentSearchResult.Hit> hits, String ticketText, AppSettings.Incidents cfg,
                           SentenceScorer scorer, int maxIncidents) {
        List<Entry> entries = new ArrayList<>();
        List<Set<String>> entryWords = new ArrayList<>();
        int merged = 0;
        int dropped = 0;
        for (IncidentSearchResult.Hit h : hits) {
            // Compare fixes without their work-log noise, or "Called user" chatter makes identical fixes look different.
            Set<String> words = words(trim(h.resolution(), ticketText, cfg, null).text());
            int same = -1;
            for (int i = 0; i < entries.size() && same < 0; i++) {
                if (jaccard(words, entryWords.get(i)) >= cfg.duplicateSimilarity) {
                    same = i;
                }
            }
            if (same >= 0) {
                // Hits arrive best first, so the entry already kept is the better (usually newer) one.
                entries.get(same).sameFixAs().add(h.number());
                merged++;
                continue;
            }
            if (entries.size() >= maxIncidents) {
                continue;
            }
            Trimmed t = trim(h.resolution(), ticketText, cfg, scorer);
            dropped += t.dropped();
            entries.add(new Entry(h, t.text(), new ArrayList<>()));
            entryWords.add(words);
        }
        return new Result(entries, merged, dropped);
    }

    record Trimmed(String text, int dropped) {}

    static Trimmed trim(String resolution, String ticketText, AppSettings.Incidents cfg, SentenceScorer scorer) {
        List<String> sentences = Arrays.stream(SENTENCE_END.split(resolution.trim()))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        boolean[] keep = new boolean[sentences.size()];
        List<Integer> optional = new ArrayList<>();
        for (int i = 0; i < sentences.size(); i++) {
            String s = sentences.get(i);
            if (STEP.matcher(s).matches()) {
                keep[i] = true;
            } else if (!NOISE.matcher(s).matches()) {
                optional.add(i);
            }
        }
        int length = resolution.length();
        if (scorer != null && length > cfg.compressAboveChars && optional.size() > cfg.compressKeepSentences) {
            try {
                float[] scores = scorer.score(ticketText, optional.stream().map(sentences::get).toList());
                List<Integer> byScore = IntStream.range(0, optional.size()).boxed()
                        .sorted(Comparator.comparingDouble((Integer i) -> scores[i]).reversed()).toList();
                for (int rank = 0; rank < byScore.size(); rank++) {
                    int j = byScore.get(rank);
                    if (rank < cfg.compressKeepSentences || scores[j] >= cfg.compressMinScore) {
                        keep[optional.get(j)] = true;
                    }
                }
            } catch (Exception e) {
                optional.forEach(i -> keep[i] = true);
            }
        } else {
            optional.forEach(i -> keep[i] = true);
        }
        StringBuilder out = new StringBuilder();
        int dropped = 0;
        for (int i = 0; i < sentences.size(); i++) {
            if (keep[i]) {
                out.append(out.length() == 0 ? "" : STEP.matcher(sentences.get(i)).matches() ? "\n" : " ").append(sentences.get(i));
            } else {
                dropped++;
            }
        }
        // Never send an empty resolution: if everything looked like noise, the original is the safer choice.
        return out.length() == 0 ? new Trimmed(resolution.trim(), 0) : new Trimmed(out.toString(), dropped);
    }

    static Set<String> words(String text) {
        Set<String> out = new HashSet<>();
        for (String w : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (w.length() > 2) {
                out.add(w);
            }
        }
        return out;
    }

    static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0;
        }
        int common = 0;
        for (String w : a) {
            common += b.contains(w) ? 1 : 0;
        }
        return (double) common / (a.size() + b.size() - common);
    }
}
