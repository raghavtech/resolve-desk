package com.resolvedesk.index;

import com.resolvedesk.config.AppSettings;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.CharArraySet;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.analysis.de.GermanAnalyzer;
import org.apache.lucene.analysis.en.EnglishAnalyzer;
import org.apache.lucene.analysis.es.SpanishAnalyzer;
import org.apache.lucene.analysis.fr.FrenchAnalyzer;
import org.apache.lucene.analysis.it.ItalianAnalyzer;
import org.apache.lucene.analysis.nl.DutchAnalyzer;
import org.apache.lucene.analysis.pt.PortugueseAnalyzer;
import org.apache.lucene.analysis.ru.RussianAnalyzer;
import org.apache.lucene.analysis.standard.StandardAnalyzer;

public final class AnalyzerFactory {
    private AnalyzerFactory() {}

    public static Analyzer create(AppSettings.IndexSpec spec) {
        CharArraySet stop = spec.removeStopwords ? defaultStopwords(spec.language) : CharArraySet.EMPTY_SET;
        if (!spec.stemming) {
            return new StandardAnalyzer(stop);
        }
        return switch (spec.language) {
            case "english" -> new EnglishAnalyzer(stop);
            case "german" -> new GermanAnalyzer(stop);
            case "french" -> new FrenchAnalyzer(stop);
            case "spanish" -> new SpanishAnalyzer(stop);
            case "italian" -> new ItalianAnalyzer(stop);
            case "portuguese" -> new PortugueseAnalyzer(stop);
            case "dutch" -> new DutchAnalyzer(stop);
            case "russian" -> new RussianAnalyzer(stop);
            case "cjk" -> new CJKAnalyzer(stop);
            default -> new StandardAnalyzer(stop);
        };
    }

    private static CharArraySet defaultStopwords(String language) {
        return switch (language) {
            case "german" -> GermanAnalyzer.getDefaultStopSet();
            case "french" -> FrenchAnalyzer.getDefaultStopSet();
            case "spanish" -> SpanishAnalyzer.getDefaultStopSet();
            case "italian" -> ItalianAnalyzer.getDefaultStopSet();
            case "portuguese" -> PortugueseAnalyzer.getDefaultStopSet();
            case "dutch" -> DutchAnalyzer.getDefaultStopSet();
            case "russian" -> RussianAnalyzer.getDefaultStopSet();
            case "cjk" -> CJKAnalyzer.getDefaultStopSet();
            default -> EnglishAnalyzer.getDefaultStopSet();
        };
    }
}
