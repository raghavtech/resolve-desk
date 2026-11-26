package com.resolvedesk.index;

public record ChunkRecord(int doc, String fileId, String path, String filename, String ext, String title, String section,
                          int chunkIndex, int page, int pageEnd, int start, int end, String text, String hash) {}
