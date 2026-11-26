package com.resolvedesk.parse;

import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Turns Tika's XHTML event stream into clean text while recording page and heading offsets.
 * Whitespace is normalized as text arrives, so the recorded offsets always match the final string.
 */
class StructuredTextHandler extends DefaultHandler {
    private static final Set<String> BLOCKS = Set.of("p", "div", "li", "tr", "table", "ul", "ol", "pre", "blockquote",
            "section", "article", "h1", "h2", "h3", "h4", "h5", "h6");
    private static final Set<String> HEADINGS = Set.of("h1", "h2", "h3", "h4", "h5", "h6");
    private static final Set<String> SKIPPED = Set.of("head", "script", "style");

    private final int maxChars;
    private final StringBuilder out = new StringBuilder();
    private final List<Integer> pageStarts = new ArrayList<>();
    private final List<ParsedDocument.Heading> headings = new ArrayList<>();
    private StringBuilder headingText;
    private int headingOffset;
    private int skipDepth;
    private boolean limitReached;

    StructuredTextHandler(int maxChars) {
        this.maxChars = maxChars;
    }

    private static final class LimitReachedException extends SAXException {
        LimitReachedException() {
            super("Character limit reached");
        }
    }

    boolean limitReached() {
        return limitReached;
    }

    ParsedDocument result(String title) {
        int end = out.length();
        while (end > 0 && Character.isWhitespace(out.charAt(end - 1))) {
            end--;
        }
        out.setLength(end);
        return new ParsedDocument(out.toString(), title,
                pageStarts.stream().mapToInt(Integer::intValue).toArray(), headings, limitReached);
    }

    @Override
    public void startElement(String uri, String localName, String qName, Attributes attrs) {
        String tag = tag(localName, qName);
        if (SKIPPED.contains(tag)) {
            skipDepth++;
            return;
        }
        if (skipDepth > 0) {
            return;
        }
        if (tag.equals("div") && "page".equals(attrs.getValue("class"))) {
            paragraphBreak();
            pageStarts.add(out.length());
        } else if (BLOCKS.contains(tag)) {
            paragraphBreak();
        } else if (tag.equals("br")) {
            lineBreak();
        } else if (tag.equals("td") || tag.equals("th")) {
            separator();
        }
        if (HEADINGS.contains(tag)) {
            headingText = new StringBuilder();
            headingOffset = out.length();
        }
    }

    @Override
    public void endElement(String uri, String localName, String qName) {
        String tag = tag(localName, qName);
        if (SKIPPED.contains(tag)) {
            skipDepth--;
            return;
        }
        if (skipDepth > 0) {
            return;
        }
        if (HEADINGS.contains(tag) && headingText != null) {
            String heading = headingText.toString().replaceAll("\\s+", " ").trim();
            if (!heading.isEmpty()) {
                headings.add(new ParsedDocument.Heading(headingOffset, heading));
            }
            headingText = null;
        }
        if (BLOCKS.contains(tag)) {
            paragraphBreak();
        }
    }

    @Override
    public void characters(char[] ch, int start, int length) throws SAXException {
        if (skipDepth > 0) {
            return;
        }
        if (headingText != null) {
            headingText.append(ch, start, length);
        }
        for (int i = start; i < start + length; i++) {
            append(ch[i]);
        }
        if (out.length() >= maxChars) {
            limitReached = true;
            throw new LimitReachedException();
        }
    }

    @Override
    public void ignorableWhitespace(char[] ch, int start, int length) throws SAXException {
        characters(ch, start, length);
    }

    private void append(char c) {
        if (c == '\r') {
            return;
        }
        if (c == '\n') {
            lineBreak();
            return;
        }
        if (c == ' ' || c == '\t' || c == ' ' || c == '​' || c == '\f') {
            int len = out.length();
            if (len > 0 && !Character.isWhitespace(out.charAt(len - 1))) {
                out.append(' ');
            }
            return;
        }
        if (Character.isISOControl(c) || c == '￾' || c == '￿') {
            return;
        }
        int len = out.length();
        // Rejoin words split across PDF line wraps ("infor-\nmation").
        if (Character.isLowerCase(c) && len >= 3 && out.charAt(len - 1) == '\n' && out.charAt(len - 2) == '-'
                && Character.isLetter(out.charAt(len - 3))) {
            out.setLength(len - 2);
        }
        out.append(c);
    }

    private void lineBreak() {
        trimTrailingSpace();
        int len = out.length();
        if (len == 0 || (len >= 2 && out.charAt(len - 1) == '\n' && out.charAt(len - 2) == '\n')) {
            return;
        }
        out.append('\n');
    }

    private void paragraphBreak() {
        trimTrailingSpace();
        int len = out.length();
        if (len == 0) {
            return;
        }
        if (out.charAt(len - 1) != '\n') {
            out.append("\n\n");
        } else if (len < 2 || out.charAt(len - 2) != '\n') {
            out.append('\n');
        }
    }

    private void separator() {
        int len = out.length();
        if (len > 0 && !Character.isWhitespace(out.charAt(len - 1))) {
            out.append(" | ");
        }
    }

    private void trimTrailingSpace() {
        int len = out.length();
        while (len > 0 && out.charAt(len - 1) == ' ') {
            len--;
        }
        out.setLength(len);
    }

    private static String tag(String localName, String qName) {
        String name = localName == null || localName.isEmpty() ? qName : localName;
        return name.toLowerCase(Locale.ROOT);
    }
}
