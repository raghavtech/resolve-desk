package com.resolvedesk.incident;

import com.resolvedesk.search.SearchResult;

import java.time.Instant;
import java.util.List;

/**
 * Similar past incidents and matching knowledge articles for one ticket, ranked separately: articles are the
 * documented procedure, incidents show how the problem was actually fixed.
 */
public record IncidentSearchResult(List<Hit> hits, List<ArticleHit> articles, Coverage knowledge, List<String> queries,
                                   List<String> expansions, List<SearchResult.Stage> trace, List<String> warnings,
                                   Scoring scoring, long totalMillis) {

    /**
     * One past incident. {@code relevance} is the reranker score, or the normalized fused score without one.
     * {@code relevanceRank} is where it stood on relevance alone, so the UI can show what metadata and recency
     * changed. {@code metadataMatch} is 0 to 1, or null when the ticket had no metadata to compare.
     */
    public record Hit(int rank, int relevanceRank, String number, Ticket.Category category, String shortDescription,
                      String description, String resolution, String assignmentGroup, String product, String location,
                      Instant openedAt, Instant resolvedAt, double ageDays, Integer keywordRank, Integer vectorRank,
                      Float vectorScore, int matchedQueries, boolean expansionMatch, double fusedScore,
                      Float rerankScore, double relevance, Double metadataMatch, double recency, double score,
                      ChangeRef change) {}

    /**
     * The change event that makes a source outdated: for an incident, one that took effect after it was resolved;
     * for an article, one after its last update.
     */
    public record ChangeRef(String id, String title, java.time.Instant effectiveAt) {
        static ChangeRef of(ChangeEvent c) {
            return c == null ? null : new ChangeRef(c.id(), c.title(), c.effectiveAt());
        }
    }

    /** One published, active knowledge article. Its age is measured from its last update. */
    public record ArticleHit(int rank, int relevanceRank, String number, Ticket.Category category, String title,
                             String symptoms, String cause, String steps, List<String> keywords, String product,
                             String location, Instant updatedAt, double ageDays, Integer keywordRank,
                             Integer vectorRank, int matchedQueries, boolean expansionMatch, double fusedScore,
                             Float rerankScore, double relevance, Double metadataMatch, double recency, double score,
                             ChangeRef change) {}

    /**
     * Whether a published article documents this issue. When it doesn't, the UI suggests drafting one.
     *
     * @param searched false when knowledge search is off or no articles exist, so "not covered" means nothing
     */
    public record Coverage(boolean searched, boolean covered, String bestArticle, Double bestRelevance,
                           double threshold) {}

    /** The settings this result was ranked with. */
    public record Scoring(boolean rerank, boolean recency, double halfLifeDays, double weight, int maxAgeDays,
                          String metadataMode, double metadataWeight, boolean changeAware, double changeWeight) {}
}
