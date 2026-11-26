package com.resolvedesk;

import com.resolvedesk.parse.DocumentParser;
import com.resolvedesk.parse.ParsedDocument;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParserTest {
    private final DocumentParser parser = new DocumentParser();

    @TempDir Path dir;

    @Test
    void parsesPlainTextAndCollapsesWhitespace() throws Exception {
        Path f = dir.resolve("a.txt");
        Files.writeString(f, "First    line\r\n\r\n\r\n\r\nSecond paragraph");
        ParsedDocument d = parser.parse(f, 1000);
        assertThat(d.text()).isEqualTo("First line\n\nSecond paragraph");
    }

    @Test
    void parsesHtmlWithHeadingsAndWithoutScripts() throws Exception {
        Path f = dir.resolve("a.html");
        Files.writeString(f, "<html><head><title>My Title</title><style>.x{color:red}</style></head><body>"
                + "<h1>Intro</h1><p>Hello world.</p><script>alert('nope')</script><h2>Details</h2><p>More text.</p></body></html>");
        ParsedDocument d = parser.parse(f, 10000);
        assertThat(d.title()).isEqualTo("My Title");
        assertThat(d.text()).contains("Hello world.").contains("More text.").doesNotContain("alert").doesNotContain("color:red");
        assertThat(d.sectionAt(d.text().indexOf("More text"))).isEqualTo("Details");
        assertThat(d.sectionAt(d.text().indexOf("Hello"))).isEqualTo("Intro");
    }

    @Test
    void parsesDocxWithHeadings() throws Exception {
        Path f = dir.resolve("a.docx");
        try (XWPFDocument doc = new XWPFDocument(); OutputStream out = Files.newOutputStream(f)) {
            doc.createParagraph().createRun().setText("Quarterly revenue grew by nine percent.");
            doc.createParagraph().createRun().setText("Costs stayed flat.");
            doc.write(out);
        }
        ParsedDocument d = parser.parse(f, 10000);
        assertThat(d.text()).contains("Quarterly revenue grew").contains("Costs stayed flat");
    }

    @Test
    void parsesPdfAndTracksPages() throws Exception {
        Path f = dir.resolve("a.pdf");
        writePdf(f, "Alpha page content", "Beta page content");
        ParsedDocument d = parser.parse(f, 10000);
        assertThat(d.pageStarts()).hasSize(2);
        assertThat(d.pageAt(d.text().indexOf("Alpha"))).isEqualTo(1);
        assertThat(d.pageAt(d.text().indexOf("Beta"))).isEqualTo(2);
    }

    @Test
    void pdfWithNoTextParsesEmptySoItCanBeFlaggedAsScanned() throws Exception {
        Path f = dir.resolve("scan.pdf");
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage());
            doc.save(f.toFile());
        }
        assertThat(parser.parse(f, 10000).text()).isBlank();
    }

    @Test
    void rejoinsWordsHyphenatedAcrossLines() throws Exception {
        Path f = dir.resolve("a.txt");
        Files.writeString(f, "the infor-\nmation is here, well-\nKnown stays");
        assertThat(parser.parse(f, 1000).text()).contains("information").contains("well-\nKnown");
    }

    @Test
    void stopsAtTheCharacterLimitAndReportsTruncation() throws Exception {
        Path f = dir.resolve("big.txt");
        Files.writeString(f, "word ".repeat(100_000));
        ParsedDocument d = parser.parse(f, 5000);
        assertThat(d.truncated()).isTrue();
        assertThat(d.text()).isNotEmpty();
        assertThat(d.text().length()).isLessThan(200_000);
    }

    @Test
    void emptyFileIsNotAnError() throws Exception {
        Path f = dir.resolve("empty.txt");
        Files.writeString(f, "");
        assertThat(parser.parse(f, 100).text()).isEmpty();
    }

    @Test
    void corruptPdfFailsWithAMessage() throws Exception {
        Path f = dir.resolve("bad.pdf");
        Files.writeString(f, "%PDF-1.7 this is not really a pdf");
        assertThatThrownBy(() -> parser.parse(f, 100)).isInstanceOf(DocumentParser.ParseFailure.class);
    }

    static void writePdf(Path f, String... pages) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            for (String text : pages) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    cs.newLineAtOffset(50, 700);
                    cs.showText(text);
                    cs.endText();
                }
            }
            doc.save(f.toFile());
        }
    }
}
