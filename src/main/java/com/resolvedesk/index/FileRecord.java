package com.resolvedesk.index;

public record FileRecord(String id, String path, String ext, long size, long mtime, Status status, String error,
                         int chunks, long chars, int pages, boolean truncated, long indexedAt) {
    /** EMPTY means the file parsed but held no text, which usually indicates a scanned PDF. */
    public enum Status { INDEXED, EMPTY, FAILED }
}
