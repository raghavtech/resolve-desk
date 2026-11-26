package com.resolvedesk.search;

public record SearchHit(int rank, String fileId, String path, String filename, String ext, String title, String section,
                        int chunkIndex, int page, int pageEnd, String text, String snippet, double score,
                        Integer keywordRank, Float keywordScore, Integer vectorRank, Float vectorScore,
                        double fusedScore, Float rerankScore) {}
