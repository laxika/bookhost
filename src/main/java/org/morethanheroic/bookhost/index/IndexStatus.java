package org.morethanheroic.bookhost.index;

import java.time.Instant;
import java.util.List;

/**
 * Snapshot of the index and of the current (or last) library scan.
 */
public record IndexStatus(
        boolean scanning,
        boolean cancelRequested,
        String phase,
        Instant lastScanStartedAt,
        Instant lastScanFinishedAt,
        int pdfFilesFound,
        int archivesFound,
        int toIndex,
        int processed,
        int indexed,
        int noText,
        int failed,
        int unchanged,
        int removed,
        String lastError,
        long booksInIndex,
        long pagesInIndex,
        List<String> libraryFolders,
        List<Failure> recentFailures
) {

    public record Failure(String path, String error) {
    }
}
