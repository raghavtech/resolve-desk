package com.resolvedesk.parse;

import java.util.List;

/**
 * @param pageStarts text offset where each page begins, empty for formats without pages
 * @param headings   headings in document order, used to label chunks with their section
 */
public record ParsedDocument(String text, String title, int[] pageStarts, List<Heading> headings, boolean truncated) {
    public record Heading(int offset, String text) {}

    public int pageAt(int offset) {
        int page = 0;
        for (int i = 0; i < pageStarts.length && pageStarts[i] <= offset; i++) {
            page = i + 1;
        }
        return page;
    }

    public String sectionAt(int offset) {
        String section = null;
        for (Heading h : headings) {
            if (h.offset() > offset) {
                break;
            }
            section = h.text();
        }
        return section;
    }
}
