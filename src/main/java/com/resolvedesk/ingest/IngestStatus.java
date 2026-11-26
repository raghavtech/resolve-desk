package com.resolvedesk.ingest;

import java.util.List;

public record IngestStatus(State state, String message, long startedAt, long finishedAt,
                           long filesFound, long filesToProcess, long filesDone, long filesFailed, long filesEmpty,
                           long filesDeleted, long bytesTotal, long bytesDone, long chunks, double chunksPerSecond,
                           long etaSeconds, List<String> currentFiles, List<String> recentErrors) {
    public enum State { IDLE, SCANNING, RUNNING, CANCELLING, DONE, CANCELLED, FAILED }
}
