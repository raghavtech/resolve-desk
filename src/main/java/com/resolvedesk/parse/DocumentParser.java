package com.resolvedesk.parse;

import org.apache.tika.exception.EncryptedDocumentException;
import org.apache.tika.exception.ZeroByteFileException;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.pdf.PDFParserConfig;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;

@Component
public class DocumentParser {
    private final AutoDetectParser parser = new AutoDetectParser();

    public static class ParseFailure extends Exception {
        public ParseFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public ParsedDocument parse(Path file, int maxChars) throws ParseFailure {
        StructuredTextHandler handler = new StructuredTextHandler(maxChars);
        Metadata metadata = new Metadata();
        metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, file.getFileName().toString());

        PDFParserConfig pdf = new PDFParserConfig();
        pdf.setExtractInlineImages(false);
        pdf.setExtractUniqueInlineImagesOnly(true);
        ParseContext context = new ParseContext();
        context.set(PDFParserConfig.class, pdf);

        try (TikaInputStream in = TikaInputStream.get(file, metadata)) {
            parser.parse(in, handler, metadata, context);
        } catch (ZeroByteFileException e) {
            return new ParsedDocument("", null, new int[0], List.of(), false);
        } catch (EncryptedDocumentException e) {
            throw new ParseFailure("The document is password protected.", e);
        } catch (Exception e) {
            // Hitting the character limit aborts the SAX stream, and Tika may rethrow it wrapped.
            if (!handler.limitReached()) {
                throw new ParseFailure(e.getClass().getSimpleName() + ": " + e.getMessage(), e);
            }
        }
        String title = metadata.get(TikaCoreProperties.TITLE);
        return handler.result(title == null || title.isBlank() ? null : title.trim());
    }
}
