package com.resolvedesk.search;

import com.resolvedesk.config.AppSettings;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/** Null optional fields fall back to the saved settings. */
public record SearchRequest(@NotBlank @Size(max = 10000) String query, AppSettings.RetrievalMode mode, Boolean rerank,
                            Integer topK, List<String> extensions, String pathPrefix) {}
