package org.morethanheroic.bookhost.search;

import java.util.List;

/**
 * JSON response types of the search API.
 */
public final class SearchModels {

    private SearchModels() {
    }

    public record SearchResponse(
            String query,
            long totalBooks,
            long totalPages,
            int offset,
            int limit,
            long tookMs,
            List<BookHit> books
    ) {
    }

    public record BookHit(
            BookInfo book,
            float score,
            long matchingPages,
            List<PageHit> pages
    ) {
    }

    public record PageHit(
            int page,
            float score,
            List<Snippet> snippets
    ) {
    }

    /**
     * A matching paragraph (or a window of it, when the paragraph is very long).
     *
     * @param text        the plain paragraph text
     * @param highlighted the same text with matches wrapped in {@code **double asterisks**}
     * @param highlights  character ranges of the matches within {@code text}
     */
    public record Snippet(
            String text,
            String highlighted,
            List<Range> highlights
    ) {
    }

    public record Range(int start, int end) {
    }

    public record BookListResponse(
            String query,
            long totalBooks,
            long totalPages,
            int offset,
            int limit,
            long tookMs,
            List<BookMatch> books
    ) {
    }

    public record BookMatch(
            String bookId,
            String fileName,
            String title,
            String author,
            long matchingPages
    ) {
    }

    /**
     * @param path         where the book is; for a PDF in an archive {@code D:\x.rar!/folder/book.pdf}
     * @param archive      for a PDF in an archive: the archive file on disk, otherwise null
     * @param archiveEntry for a PDF in an archive: its entry path, preceded by the paths of nested archives
     */
    public record BookInfo(
            String bookId,
            String fileName,
            String title,
            String author,
            String path,
            String archive,
            List<String> archiveEntry,
            int pageCount,
            String status,
            String error
    ) {

        static BookInfo unknown(String bookId) {
            return new BookInfo(bookId, null, null, null, null, null, List.of(), 0, null, null);
        }

        public boolean inArchive() {
            return archive != null;
        }
    }

    public record BookSearchResponse(
            String query,
            BookInfo book,
            long matchingPages,
            int offset,
            int limit,
            List<PageHit> pages
    ) {
    }

    public record PageText(
            BookInfo book,
            int page,
            String text
    ) {
    }
}
