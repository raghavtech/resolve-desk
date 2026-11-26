package com.resolvedesk.rag;

import com.resolvedesk.index.ChunkRecord;
import com.resolvedesk.search.SearchHit;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Builds the numbered context block. Passage numbers match the hit ranks shown in the UI, so citations line up. */
final class PromptBuilder {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(context|question)}");

    private PromptBuilder() {}

    /** Substitutes in one pass, so a document that happens to contain "{question}" can't alter the prompt. */
    static String fill(String template, String context, String question) {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(out, Matcher.quoteReplacement(m.group(1).equals("context") ? context : question));
        }
        m.appendTail(out);
        return out.toString();
    }

    record Context(String text, List<Integer> ranks, boolean trimmed) {}

    static Context buildContext(List<SearchHit> hits, int maxChunks, int neighbors, int maxChars, double minRerankScore,
                                Function<SearchHit, List<ChunkRecord>> neighborLookup) {
        StringBuilder out = new StringBuilder();
        List<Integer> ranks = new ArrayList<>();
        boolean trimmed = false;
        for (SearchHit hit : hits) {
            if (ranks.size() >= maxChunks) {
                break;
            }
            // The best hit always goes in, so a question phrased in a way the reranker dislikes still gets tried.
            if (!ranks.isEmpty() && hit.rerankScore() != null && hit.rerankScore() < minRerankScore) {
                continue;
            }
            String body = neighbors > 0 ? mergeNeighbors(neighborLookup.apply(hit), hit.text()) : hit.text();
            String block = "[" + hit.rank() + "] Source: " + label(hit) + "\n" + body + "\n\n";
            if (out.length() + block.length() > maxChars) {
                int room = maxChars - out.length();
                // The top passage is kept even if it has to be cut, so a low budget can't produce an empty prompt.
                if (ranks.isEmpty() && room > 0) {
                    out.append(block, 0, room);
                    ranks.add(hit.rank());
                }
                trimmed = true;
                break;
            }
            out.append(block);
            ranks.add(hit.rank());
        }
        return new Context(out.toString().trim(), ranks, trimmed);
    }

    private static String label(SearchHit hit) {
        List<String> parts = new ArrayList<>();
        parts.add(hit.filename());
        if (hit.page() > 0) {
            parts.add(hit.pageEnd() > hit.page() ? "pages " + hit.page() + "-" + hit.pageEnd() : "page " + hit.page());
        }
        if (hit.section() != null) {
            parts.add(hit.section());
        }
        return String.join(", ", parts);
    }

    /** Joins neighboring chunks, using their offsets to drop the text they overlap on. */
    static String mergeNeighbors(List<ChunkRecord> chunks, String fallback) {
        if (chunks.isEmpty()) {
            return fallback;
        }
        StringBuilder out = new StringBuilder();
        int end = -1;
        for (ChunkRecord c : chunks) {
            if (end < 0) {
                out.append(c.text());
            } else if (c.end() > end) {
                int skip = Math.max(0, end - c.start());
                if (skip == 0) {
                    out.append("\n\n");
                }
                out.append(c.text(), Math.min(skip, c.text().length()), c.text().length());
            }
            end = Math.max(end, c.end());
        }
        return out.toString();
    }
}
