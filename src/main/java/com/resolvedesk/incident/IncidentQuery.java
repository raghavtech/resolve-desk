package com.resolvedesk.incident;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * A ticket to find resolutions for. Extra queries run alongside the ticket text and its rewrites. Null switches fall back to the saved settings. Product, location and
 * assignment group are metadata: depending on Settings they boost matching incidents or filter to them.
 */
public record IncidentQuery(@NotBlank @Size(max = 1000) String shortDescription, @Size(max = 20000) String description,
                            String category, Boolean rewrite, Boolean expand, Boolean rerank, Boolean recency,
                            Integer topK, @Size(max = 64) String excludeNumber, @Size(max = 200) String product,
                            @Size(max = 200) String location, @Size(max = 200) String assignmentGroup,
                            @Size(max = 15) List<@Size(max = 300) String> extraQueries) {

    /** Without extra queries: what every caller but the AI specialist's research loop uses. */
    public IncidentQuery(String shortDescription, String description, String category, Boolean rewrite, Boolean expand,
                         Boolean rerank, Boolean recency, Integer topK, String excludeNumber, String product,
                         String location, String assignmentGroup) {
        this(shortDescription, description, category, rewrite, expand, rerank, recency, topK, excludeNumber, product,
                location, assignmentGroup, null);
    }

    /**
     * For a repeat search of the same ticket: no model rewrite, since the text hasn't changed and the earlier
     * rewrites can be passed back in as extra queries.
     */
    public IncidentQuery withoutRewrite() {
        return new IncidentQuery(shortDescription, description, category, false, false, rerank, recency, topK,
                excludeNumber, product, location, assignmentGroup, extraQueries);
    }

    /** The same ticket, searched again with more queries, such as the critic's gap queries. */
    public IncidentQuery withExtraQueries(List<String> queries) {
        return new IncidentQuery(shortDescription, description, category, rewrite, expand, rerank, recency, topK,
                excludeNumber, product, location, assignmentGroup, queries);
    }

    /** Just the ticket text, with every switch left to the saved settings. */
    public static IncidentQuery of(String shortDescription, String description, String category) {
        return new IncidentQuery(shortDescription, description, category, null, null, null, null, null, null, null, null, null);
    }
}
