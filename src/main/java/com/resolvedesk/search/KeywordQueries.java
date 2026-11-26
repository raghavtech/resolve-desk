package com.resolvedesk.search;

import com.resolvedesk.config.AppSettings;
import com.resolvedesk.index.F;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.index.Term;
import org.apache.lucene.queryparser.classic.MultiFieldQueryParser;
import org.apache.lucene.queryparser.classic.ParseException;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.queryparser.simple.SimpleQueryParser;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.FuzzyQuery;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.util.QueryBuilder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class KeywordQueries {
    private KeywordQueries() {}

    static class InvalidQueryException extends RuntimeException {
        InvalidQueryException(String message) {
            super(message);
        }
    }

    static Query build(String text, Analyzer analyzer, AppSettings.FullText cfg) {
        Map<String, Float> fields = new LinkedHashMap<>();
        if (cfg.contentBoost > 0) {
            fields.put(F.CONTENT, cfg.contentBoost);
        }
        if (cfg.titleBoost > 0) {
            fields.put(F.TITLE, cfg.titleBoost);
        }
        if (cfg.filenameBoost > 0) {
            fields.put(F.FILENAME, cfg.filenameBoost);
        }
        if (fields.isEmpty()) {
            return new MatchNoDocsQuery("All full-text field boosts are zero");
        }

        boolean requireAll = cfg.defaultOperator == AppSettings.Operator.AND;
        Query main = cfg.syntax == AppSettings.QuerySyntax.LUCENE
                ? parseClassic(text, analyzer, fields, requireAll)
                : parseSimple(text, analyzer, fields, requireAll);

        BooleanQuery.Builder combined = new BooleanQuery.Builder()
                .add(main, requireAll ? BooleanClause.Occur.MUST : BooleanClause.Occur.SHOULD);
        if (cfg.phraseBoost > 0) {
            Query phrase = new QueryBuilder(analyzer).createPhraseQuery(F.CONTENT, text, cfg.phraseSlop);
            if (phrase != null) {
                combined.add(new BoostQuery(phrase, cfg.phraseBoost), BooleanClause.Occur.SHOULD);
            }
        }
        if (cfg.fuzzyMaxEdits > 0) {
            for (String token : tokens(text, analyzer)) {
                // Short terms would fuzzy-match almost anything.
                if (token.length() >= 4) {
                    combined.add(new BoostQuery(new FuzzyQuery(new Term(F.CONTENT, token), cfg.fuzzyMaxEdits), 0.3f),
                            BooleanClause.Occur.SHOULD);
                }
            }
        }
        return combined.build();
    }

    private static Query parseSimple(String text, Analyzer analyzer, Map<String, Float> fields, boolean requireAll) {
        SimpleQueryParser parser = new SimpleQueryParser(analyzer, fields);
        parser.setDefaultOperator(requireAll ? BooleanClause.Occur.MUST : BooleanClause.Occur.SHOULD);
        return parser.parse(text);
    }

    private static Query parseClassic(String text, Analyzer analyzer, Map<String, Float> fields, boolean requireAll) {
        MultiFieldQueryParser parser = new MultiFieldQueryParser(fields.keySet().toArray(new String[0]), analyzer, fields);
        parser.setDefaultOperator(requireAll ? QueryParser.Operator.AND : QueryParser.Operator.OR);
        try {
            return parser.parse(text);
        } catch (ParseException e) {
            throw new InvalidQueryException("Invalid Lucene query syntax: " + e.getMessage().split("\n")[0]);
        }
    }

    private static List<String> tokens(String text, Analyzer analyzer) {
        List<String> tokens = new ArrayList<>();
        try (TokenStream stream = analyzer.tokenStream(F.CONTENT, text)) {
            CharTermAttribute term = stream.addAttribute(CharTermAttribute.class);
            stream.reset();
            while (stream.incrementToken()) {
                tokens.add(term.toString());
            }
            stream.end();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return tokens;
    }
}
