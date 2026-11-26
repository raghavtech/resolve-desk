package com.resolvedesk.rag;

import com.resolvedesk.config.AppSettings;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public record AskRequest(@NotBlank @Size(max = 10000) String question, AppSettings.RetrievalMode mode, Boolean rerank,
                         List<String> extensions, String pathPrefix) {}
