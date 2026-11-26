package com.resolvedesk.search;

import java.util.List;

public record SearchResult(List<SearchHit> hits, List<Stage> trace, List<String> warnings, long totalMillis) {
    /** One pipeline step, so tuning settings shows exactly where results and time went. */
    public record Stage(String name, int results, long millis, String detail) {}
}
