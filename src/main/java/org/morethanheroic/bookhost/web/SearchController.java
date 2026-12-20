package org.morethanheroic.bookhost.web;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.morethanheroic.bookhost.index.IndexFields;
import org.morethanheroic.bookhost.search.InvalidQueryException;
import org.morethanheroic.bookhost.search.SearchModels.BookInfo;
import org.morethanheroic.bookhost.search.SearchModels.BookListResponse;
import org.morethanheroic.bookhost.search.SearchModels.PageText;
import org.morethanheroic.bookhost.search.SearchModels.SearchResponse;
import org.morethanheroic.bookhost.search.SearchService;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@Validated
@RestController
@RequestMapping("/api")
public class SearchController {

    private final SearchService searchService;
    private final PdfFileResolver pdfFiles;

    public SearchController(SearchService searchService, PdfFileResolver pdfFiles) {
        this.searchService = searchService;
        this.pdfFiles = pdfFiles;
    }

    /**
     * Full search: books ordered by relevance, with their best matching pages and the matching paragraphs.
     */
    @GetMapping("/search")
    public SearchResponse search(
            @RequestParam("q") String query,
            @RequestParam(defaultValue = "0") @Min(0) int offset,
            @RequestParam(defaultValue = "20") @Min(1) @Max(200) int limit,
            @RequestParam(defaultValue = "5") @Min(1) @Max(100) int pagesPerBook,
            @RequestParam(defaultValue = "3") @Min(0) @Max(20) int snippetsPerPage,
            @RequestParam(defaultValue = "1000") @Min(100) @Max(20000) int maxSnippetChars
    ) throws InvalidQueryException {
        return searchService.search(query, offset, limit, pagesPerBook, snippetsPerPage, maxSnippetChars);
    }

    /**
     * Compact search: just the matching books and their matching page counts, up to 10,000 per request.
     */
    @GetMapping("/search/books")
    public BookListResponse searchBooks(
            @RequestParam("q") String query,
            @RequestParam(defaultValue = "0") @Min(0) int offset,
            @RequestParam(defaultValue = "1000") @Min(1) @Max(10000) int limit
    ) throws InvalidQueryException {
        return searchService.searchBooks(query, offset, limit);
    }

    @GetMapping("/books/{bookId}")
    public BookInfo book(@PathVariable String bookId) {
        return searchService.book(bookId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown book: " + bookId));
    }

    /**
     * The full extracted text of one page (1-based), paragraphs separated by blank lines.
     */
    @GetMapping("/books/{bookId}/pages/{page}")
    public PageText page(@PathVariable String bookId, @PathVariable int page) {
        return searchService.page(bookId, page)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Unknown book or page: " + bookId + " / " + page));
    }

    /**
     * Streams the original PDF; a PDF inside an archive is extracted first. Browsers open it at a page with
     * {@code #page=N} appended to the URL.
     */
    @GetMapping("/books/{bookId}/file")
    public ResponseEntity<Resource> file(@PathVariable String bookId) throws IOException {
        BookInfo book = book(bookId);
        Path path = pdfFiles.resolve(book);
        if (path == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "The PDF is no longer on disk: " + book.path());
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.inline().filename(book.fileName(), java.nio.charset.StandardCharsets.UTF_8)
                                .build().toString())
                .body(new FileSystemResource(path));
    }

    /**
     * Books that could not be read (status {@code failed}) or have no extractable text, e.g. scans without OCR
     * (status {@code no_text}).
     */
    @GetMapping("/books/problems")
    public List<BookInfo> problems(
            @RequestParam(defaultValue = IndexFields.STATUS_FAILED) String status,
            @RequestParam(defaultValue = "1000") @Min(1) @Max(100000) int limit
    ) {
        if (!status.equals(IndexFields.STATUS_FAILED) && !status.equals(IndexFields.STATUS_NO_TEXT)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "status must be 'failed' or 'no_text'");
        }
        return searchService.booksWithStatus(status, limit);
    }
}
