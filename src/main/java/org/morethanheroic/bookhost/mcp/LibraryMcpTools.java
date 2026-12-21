package org.morethanheroic.bookhost.mcp;

import java.util.ArrayList;
import java.util.List;

import org.morethanheroic.bookhost.index.IndexStatus;
import org.morethanheroic.bookhost.index.LibraryIndexer;
import org.morethanheroic.bookhost.search.InvalidQueryException;
import org.morethanheroic.bookhost.search.SearchModels.BookHit;
import org.morethanheroic.bookhost.search.SearchModels.BookInfo;
import org.morethanheroic.bookhost.search.SearchModels.BookListResponse;
import org.morethanheroic.bookhost.search.SearchModels.BookSearchResponse;
import org.morethanheroic.bookhost.search.SearchModels.PageHit;
import org.morethanheroic.bookhost.search.SearchModels.PageText;
import org.morethanheroic.bookhost.search.SearchModels.SearchResponse;
import org.morethanheroic.bookhost.search.SearchModels.Snippet;
import org.morethanheroic.bookhost.search.SearchService;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The MCP tools models use to research the book library. Served on the same HTTP server as the web UI,
 * at {@code /mcp} (streamable HTTP, stateless).
 * <p>
 * Responses are deliberately compact: matches come as paragraphs with {@code **highlighted**} terms, and every
 * hit carries the book id and page number needed to cite it or to read around it with {@code read_pages}.
 */
@Component
public class LibraryMcpTools {

    private static final int PASSAGE_CHARS = 800;
    private static final int MAX_PAGES_PER_READ = 10;

    private final SearchService search;
    private final LibraryIndexer indexer;
    private final String publicUrl;

    public LibraryMcpTools(SearchService search, LibraryIndexer indexer,
                           @Value("${bookhost.public-url:http://localhost:${server.port:8080}}") String publicUrl) {
        this.search = search;
        this.indexer = indexer;
        this.publicUrl = publicUrl.endsWith("/") ? publicUrl.substring(0, publicUrl.length() - 1) : publicUrl;
    }

    @McpTool(name = "search_library", annotations = @McpTool.McpAnnotations(readOnlyHint = true, idempotentHint = true),
            description = """
                    Full-text search across every page of every book in the library. Returns the matching books \
                    (most relevant first), for each its best matching pages, and on each page the matching \
                    paragraphs with the matched terms in **double asterisks**. Use the book id and page number to \
                    cite, to read more context with read_pages, or to see every hit in one book with search_in_book. \
                    Query syntax (Lucene): all words must match by default; "exact phrase"; "word1 word2"~10 for \
                    words within 10 positions; OR, NOT, -word; wildcards legion*; fuzzy caesar~1; fields \
                    title:plutarch (file name or PDF title) and author:gibbon. Matching is case and accent \
                    insensitive, without stemming: search word forms explicitly (e.g. king OR kings, or king*). \
                    Matches never span two pages.""")
    public LibrarySearchResult searchLibrary(
            @McpToolParam(description = "The search query, in the syntax described above") String query,
            @McpToolParam(required = false, description = "Number of books to skip, for paging. Default 0") Integer offset,
            @McpToolParam(required = false, description = "Books to return, 1-50. Default 10") Integer limit,
            @McpToolParam(required = false, description = "Best matching pages returned per book, 1-20. Default 3") Integer pagesPerBook,
            @McpToolParam(required = false, description = "Matching paragraphs returned per page, 1-10. Default 2") Integer passagesPerPage
    ) {
        int from = clamp(offset, 0, 0, Integer.MAX_VALUE);
        int size = clamp(limit, 10, 1, 50);
        SearchResponse response = withQuery(() -> search.search(query, from, size, clamp(pagesPerBook, 3, 1, 20),
                clamp(passagesPerPage, 2, 1, 10), PASSAGE_CHARS));

        List<BookResult> books = new ArrayList<>();
        for (BookHit hit : response.books()) {
            books.add(new BookResult(hit.book().bookId(), displayTitle(hit.book()), hit.book().author(),
                    hit.book().pageCount(), hit.matchingPages(), toPages(hit.book().bookId(), hit.pages())));
        }
        return new LibrarySearchResult(response.totalBooks(), response.totalPages(),
                nextOffset(from, books.size(), response.totalBooks()), books);
    }

    @McpTool(name = "list_matching_books", annotations = @McpTool.McpAnnotations(readOnlyHint = true, idempotentHint = true),
            description = """
                    Lists every book that matches a query, with the number of matching pages in each, but no text. \
                    Cheap even for thousands of results: use it to survey which books discuss a topic and how \
                    heavily, then drill into promising books with search_in_book. Same query syntax as search_library.""")
    public BookListResult listMatchingBooks(
            @McpToolParam(description = "The search query") String query,
            @McpToolParam(required = false, description = "Number of books to skip, for paging. Default 0") Integer offset,
            @McpToolParam(required = false, description = "Books to return, 1-2000. Default 200") Integer limit
    ) {
        int from = clamp(offset, 0, 0, Integer.MAX_VALUE);
        BookListResponse response = withQuery(() -> search.searchBooks(query, from, clamp(limit, 200, 1, 2000)));
        List<BookListEntry> books = response.books().stream()
                .map(b -> new BookListEntry(b.bookId(), b.title() != null ? b.title() + " (" + b.fileName() + ")" : b.fileName(),
                        b.author(), b.matchingPages()))
                .toList();
        return new BookListResult(response.totalBooks(), response.totalPages(),
                nextOffset(from, books.size(), response.totalBooks()), books);
    }

    @McpTool(name = "search_in_book", annotations = @McpTool.McpAnnotations(readOnlyHint = true, idempotentHint = true),
            description = """
                    Finds every page of one book that matches a query, with the matching paragraphs. Pages are in \
                    page order by default, which is best for following an argument or narrative through a book. \
                    Same query syntax as search_library.""")
    public InBookResult searchInBook(
            @McpToolParam(description = "The book id, from search_library or list_matching_books") String bookId,
            @McpToolParam(description = "The search query") String query,
            @McpToolParam(required = false, description = "'page' (default) for page order or 'relevance'") String order,
            @McpToolParam(required = false, description = "Number of matching pages to skip, for paging. Default 0") Integer offset,
            @McpToolParam(required = false, description = "Pages to return, 1-100. Default 20") Integer limit,
            @McpToolParam(required = false, description = "Matching paragraphs per page, 1-10. Default 3") Integer passagesPerPage
    ) {
        int from = clamp(offset, 0, 0, Integer.MAX_VALUE);
        boolean pageOrder = order == null || !order.equalsIgnoreCase("relevance");
        BookSearchResponse response = withQuery(() -> search.searchInBook(bookId, query, pageOrder, from,
                        clamp(limit, 20, 1, 100), clamp(passagesPerPage, 3, 1, 10), PASSAGE_CHARS))
                .orElseThrow(() -> unknownBook(bookId));
        List<PageResult> pages = toPages(bookId, response.pages());
        return new InBookResult(bookId, displayTitle(response.book()), response.book().author(),
                response.book().pageCount(), response.matchingPages(),
                nextOffset(from, pages.size(), response.matchingPages()), pages);
    }

    @McpTool(name = "read_pages", annotations = @McpTool.McpAnnotations(readOnlyHint = true, idempotentHint = true),
            description = """
                    Returns the full extracted text of a range of pages of a book (at most 10 pages per call), \
                    paragraphs separated by blank lines. Use it to read the context around a search hit before \
                    drawing conclusions or quoting. Page numbers are PDF page numbers (1-based), which can differ \
                    from the numbers printed in the book.""")
    public PagesResult readPages(
            @McpToolParam(description = "The book id") String bookId,
            @McpToolParam(description = "First page to read (1-based)") int fromPage,
            @McpToolParam(required = false, description = "Last page to read, inclusive. Default: same as fromPage. At most fromPage + 9") Integer toPage
    ) {
        BookInfo book = search.book(bookId).orElseThrow(() -> unknownBook(bookId));
        int first = Math.max(1, fromPage);
        int last = toPage == null ? first : Math.min(toPage, first + MAX_PAGES_PER_READ - 1);
        if (book.pageCount() > 0) {
            last = Math.min(last, book.pageCount());
        }
        if (book.pageCount() > 0 && first > book.pageCount()) {
            throw new IllegalArgumentException("The book has only " + book.pageCount() + " pages");
        }
        List<PageContent> pages = new ArrayList<>();
        for (int page = first; page <= last; page++) {
            String text = search.page(bookId, page).map(PageText::text).orElse("");
            pages.add(new PageContent(page, text.isEmpty() ? "(no text on this page)" : text, pdfUrl(bookId, page)));
        }
        return new PagesResult(bookId, displayTitle(book), book.author(), book.pageCount(), pages);
    }

    @McpTool(name = "get_book", annotations = @McpTool.McpAnnotations(readOnlyHint = true, idempotentHint = true),
            description = "Metadata of one book: title, author, file name, page count, indexing status and a link to the PDF.")
    public BookDetails getBook(@McpToolParam(description = "The book id") String bookId) {
        BookInfo book = search.book(bookId).orElseThrow(() -> unknownBook(bookId));
        return new BookDetails(book.bookId(), book.title(), book.author(), book.fileName(), book.path(),
                book.pageCount(), book.status(), book.error(), pdfUrl(bookId, null));
    }

    @McpTool(name = "library_status", annotations = @McpTool.McpAnnotations(readOnlyHint = true, idempotentHint = true),
            description = """
                    Size of the library (books and pages indexed) and whether indexing is still running. While \
                    indexing runs, searches only cover the books indexed so far. lastScanError is set when the \
                    last scan stopped with an error, so the index may be incomplete.""")
    public StatusResult libraryStatus() {
        IndexStatus status = indexer.status();
        return new StatusResult(status.booksInIndex(), status.pagesInIndex(), status.scanning(),
                status.scanning() ? status.processed() + " of " + status.toIndex() + " new or changed files processed" : null,
                status.lastError(), status.libraryFolders());
    }

    private List<PageResult> toPages(String bookId, List<PageHit> pages) {
        return pages.stream()
                .map(page -> new PageResult(page.page(),
                        page.snippets().stream().map(Snippet::highlighted).toList(),
                        pdfUrl(bookId, page.page())))
                .toList();
    }

    private String pdfUrl(String bookId, Integer page) {
        return publicUrl + "/api/books/" + bookId + "/file" + (page == null ? "" : "#page=" + page);
    }

    private static String displayTitle(BookInfo book) {
        if (book.title() == null) {
            return book.fileName();
        }
        return book.title() + " (" + book.fileName() + ")";
    }

    private static Integer nextOffset(int offset, int returned, long total) {
        long next = (long) offset + returned;
        return returned > 0 && next < total ? (int) next : null;
    }

    private static int clamp(Integer value, int defaultValue, int min, int max) {
        int v = value == null ? defaultValue : value;
        return Math.max(min, Math.min(max, v));
    }

    private static <T> T withQuery(QueryCall<T> call) {
        try {
            return call.run();
        } catch (InvalidQueryException e) {
            throw new IllegalArgumentException(e.getMessage() + ". Check quotes and parentheses are balanced; "
                    + "escape special characters (+ - && || ! ( ) { } [ ] ^ \" ~ * ? : \\ /) with a backslash.");
        }
    }

    @FunctionalInterface
    private interface QueryCall<T> {
        T run() throws InvalidQueryException;
    }

    private static IllegalArgumentException unknownBook(String bookId) {
        return new IllegalArgumentException("No book with id '" + bookId + "'. Use ids returned by the search tools.");
    }

    public record LibrarySearchResult(long totalBooks, long totalPages, Integer nextOffset, List<BookResult> books) {
    }

    public record BookResult(String bookId, String title, String author, int pageCount, long matchingPages,
                             List<PageResult> pages) {
    }

    public record PageResult(int page, List<String> passages, String pdfUrl) {
    }

    public record BookListResult(long totalBooks, long totalPages, Integer nextOffset, List<BookListEntry> books) {
    }

    public record BookListEntry(String bookId, String title, String author, long matchingPages) {
    }

    public record InBookResult(String bookId, String title, String author, int pageCount, long matchingPages,
                               Integer nextOffset, List<PageResult> pages) {
    }

    public record PagesResult(String bookId, String title, String author, int pageCount, List<PageContent> pages) {
    }

    public record PageContent(int page, String text, String pdfUrl) {
    }

    public record BookDetails(String bookId, String title, String author, String fileName, String path,
                              int pageCount, String status, String error, String pdfUrl) {
    }

    public record StatusResult(long booksInIndex, long pagesInIndex, boolean indexingRunning, String indexingProgress,
                               String lastScanError, List<String> libraryFolders) {
    }
}
