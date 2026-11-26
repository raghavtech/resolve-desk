package com.resolvedesk.chunk;

import com.resolvedesk.config.AppSettings;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Splits text into overlapping slices. Chunks are exact substrings, so their offsets map back to the source. */
public final class Chunker {
    private static final Pattern PARAGRAPH = Pattern.compile("\\n\\s*\\n");
    // Prefer ending on a paragraph, as long as that still leaves the chunk at least this full.
    private static final double MIN_FILL_FOR_PARAGRAPH_CUT = 0.6;

    private Chunker() {}

    private record Unit(int start, int end, boolean endsParagraph) {}

    public static List<Chunk> chunk(String text, AppSettings.IndexSpec spec) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<int[]> ranges = spec.chunkStrategy == AppSettings.ChunkStrategy.FIXED
                ? fixed(text, spec.chunkSize, spec.chunkOverlap)
                : recursive(text, spec.chunkSize, spec.chunkOverlap);
        mergeShortTail(ranges, spec.minChunkSize);

        List<Chunk> chunks = new ArrayList<>(ranges.size());
        for (int[] r : ranges) {
            int start = r[0];
            int end = r[1];
            while (start < end && Character.isWhitespace(text.charAt(start))) {
                start++;
            }
            while (end > start && Character.isWhitespace(text.charAt(end - 1))) {
                end--;
            }
            if (end > start) {
                chunks.add(new Chunk(chunks.size(), text.substring(start, end), start, end));
            }
        }
        return chunks;
    }

    private static void mergeShortTail(List<int[]> ranges, int minChunkSize) {
        if (ranges.size() < 2) {
            return;
        }
        int[] last = ranges.get(ranges.size() - 1);
        int[] previous = ranges.get(ranges.size() - 2);
        if (last[1] - previous[1] < minChunkSize) {
            previous[1] = last[1];
            ranges.remove(ranges.size() - 1);
        }
    }

    private static List<int[]> fixed(String text, int size, int overlap) {
        List<int[]> ranges = new ArrayList<>();
        int step = size - overlap;
        for (int start = 0; start < text.length(); start += step) {
            int end = safeBoundary(text, Math.min(start + size, text.length()));
            ranges.add(new int[] {safeBoundary(text, start), end});
            if (end == text.length()) {
                break;
            }
        }
        return ranges;
    }

    private static List<int[]> recursive(String text, int size, int overlap) {
        List<Unit> units = units(text, size);
        List<int[]> ranges = new ArrayList<>();
        int first = 0;
        while (first < units.size()) {
            int start = units.get(first).start;
            int last = first;
            while (last + 1 < units.size() && units.get(last + 1).end - start <= size) {
                last++;
            }
            if (last + 1 < units.size()) {
                for (int i = last; i > first; i--) {
                    if (units.get(i).endsParagraph && units.get(i).end - start >= size * MIN_FILL_FOR_PARAGRAPH_CUT) {
                        last = i;
                        break;
                    }
                }
            }
            int end = units.get(last).end;
            ranges.add(new int[] {start, end});
            if (last + 1 >= units.size()) {
                break;
            }
            int next = last + 1;
            while (next - 1 > first && end - units.get(next - 1).start <= overlap) {
                next--;
            }
            first = next;
        }
        return ranges;
    }

    private static List<Unit> units(String text, int maxLength) {
        List<Unit> units = new ArrayList<>();
        BreakIterator sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
        Matcher paragraphs = PARAGRAPH.matcher(text);
        int position = 0;
        while (position < text.length()) {
            int paragraphEnd = text.length();
            int nextStart = text.length();
            if (paragraphs.find()) {
                paragraphEnd = paragraphs.start();
                nextStart = paragraphs.end();
            }
            addSentences(text, position, paragraphEnd, maxLength, sentences, units);
            position = nextStart;
        }
        return units;
    }

    private static void addSentences(String text, int from, int to, int maxLength, BreakIterator sentences, List<Unit> units) {
        if (to <= from) {
            return;
        }
        int before = units.size();
        sentences.setText(text.substring(from, to));
        int start = sentences.first();
        for (int end = sentences.next(); end != BreakIterator.DONE; start = end, end = sentences.next()) {
            addSentence(text, from + start, from + end, maxLength, units);
        }
        if (units.size() > before) {
            Unit last = units.remove(units.size() - 1);
            units.add(new Unit(last.start, last.end, true));
        }
    }

    private static void addSentence(String text, int start, int end, int maxLength, List<Unit> units) {
        while (end - start > maxLength) {
            int cut = lastWhitespace(text, start + maxLength / 2, start + maxLength);
            int stop = cut > 0 ? cut : safeBoundary(text, start + maxLength);
            units.add(new Unit(start, stop, false));
            start = stop;
        }
        if (end > start && !text.substring(start, end).isBlank()) {
            units.add(new Unit(start, end, false));
        }
    }

    private static int lastWhitespace(String text, int low, int high) {
        for (int i = high; i > low; i--) {
            if (Character.isWhitespace(text.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    private static int safeBoundary(String text, int offset) {
        if (offset > 0 && offset < text.length() && Character.isHighSurrogate(text.charAt(offset - 1))) {
            return offset - 1;
        }
        return offset;
    }
}
