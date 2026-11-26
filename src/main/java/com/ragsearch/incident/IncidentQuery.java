package com.ragsearch.incident;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * A ticket to find resolutions for. Null switches fall back to the saved settings. Product, location and
 * assignment group are metadata: depending on Settings they boost matching incidents or filter to them.
 */
public record IncidentQuery(@NotBlank @Size(max = 1000) String shortDescription, @Size(max = 20000) String description,
                            String category, Boolean rewrite, Boolean expand, Boolean rerank, Boolean recency,
                            Integer topK, @Size(max = 64) String excludeNumber, @Size(max = 200) String product,
                            @Size(max = 200) String location, @Size(max = 200) String assignmentGroup) {

    /** Just the ticket text, with every switch left to the saved settings. */
    public static IncidentQuery of(String shortDescription, String description, String category) {
        return new IncidentQuery(shortDescription, description, category, null, null, null, null, null, null, null, null, null);
    }
}
