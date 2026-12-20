package org.morethanheroic.bookhost;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.morethanheroic.bookhost.config.BookhostProperties;
import org.morethanheroic.bookhost.index.ArchiveReader;
import org.morethanheroic.bookhost.index.IndexStatus;
import org.morethanheroic.bookhost.index.LibraryIndexer;
import org.morethanheroic.bookhost.index.LuceneIndex;
import org.morethanheroic.bookhost.index.PdfTextExtractor;
import org.morethanheroic.bookhost.search.InvalidQueryException;
import org.morethanheroic.bookhost.search.SearchModels.BookHit;
import org.morethanheroic.bookhost.search.SearchModels.BookListResponse;
import org.morethanheroic.bookhost.search.SearchModels.PageText;
import org.morethanheroic.bookhost.search.SearchModels.SearchResponse;
import org.morethanheroic.bookhost.search.SearchModels.Snippet;
import org.morethanheroic.bookhost.search.SearchService;

class LibrarySearchTest {

    @TempDir
    Path temp;

    private Path library;
    private Path secondLibrary;
    private LuceneIndex index;
    private LibraryIndexer indexer;
    private SearchService search;

    @BeforeEach
    void setUp() throws IOException {
        library = Files.createDirectories(temp.resolve("library/nested"));
        secondLibrary = Files.createDirectories(temp.resolve("second"));

        writePdf(library.resolve("Plutarch - Lives.pdf"), List.of(
                List.of(List.of("The life of Pompey, who fought many wars in the east."),
                        List.of("He returned to Rome in triumph.")),
                List.of(List.of("In the spring Julius Caesar crossed the Rubicon with a single legion,",
                                "and the die was cast."),
                        List.of("The senate fled from Rome when the news arrived."),
                        List.of("Nothing else of note happened that year.")),
                List.of(List.of("Later Cae-", "sar was named dictator for life."))));
        writePdf(secondLibrary.resolve("Gibbon - Decline and Fall.pdf"), List.of(
                List.of(List.of("Rome was not built in a day, and it did not fall in one either.")),
                List.of(List.of("The emperors after Augustus ruled a vast empire."))));
        Files.writeString(secondLibrary.resolve("broken.pdf"), "this is not a pdf");

        index = new LuceneIndex(properties(temp.resolve("index"), library.getParent(), secondLibrary));
        indexer = new LibraryIndexer(properties(temp.resolve("index"), library.getParent(), secondLibrary),
                index, new PdfTextExtractor(), new ArchiveReader());
        search = new SearchService(index);
        scanAndWait();
    }

    @AfterEach
    void tearDown() throws Exception {
        indexer.shutdown();
        index.close();
    }

    @Test
    void indexesAllBooksAndRecordsFailures() {
        IndexStatus status = indexer.status();
        assertThat(status.pdfFilesFound()).isEqualTo(3);
        assertThat(status.indexed()).isEqualTo(2);
        assertThat(status.failed()).isEqualTo(1);
        assertThat(status.booksInIndex()).isEqualTo(3);
        assertThat(status.pagesInIndex()).isEqualTo(5);
        assertThat(status.recentFailures()).singleElement()
                .satisfies(f -> assertThat(f.path()).endsWith("broken.pdf"));
        assertThat(search.booksWithStatus("failed", 10)).singleElement()
                .satisfies(b -> assertThat(b.fileName()).isEqualTo("broken.pdf"));
    }

    @Test
    void phraseSearchReturnsBookPageAndParagraph() throws InvalidQueryException {
        SearchResponse response = search.search("\"julius caesar\"", 0, 10, 5, 3, 1000);

        assertThat(response.totalBooks()).isEqualTo(1);
        BookHit hit = response.books().getFirst();
        assertThat(hit.book().fileName()).isEqualTo("Plutarch - Lives.pdf");
        assertThat(hit.book().pageCount()).isEqualTo(3);
        assertThat(hit.pages()).singleElement().satisfies(page -> {
            assertThat(page.page()).isEqualTo(2);
            assertThat(page.snippets()).singleElement().satisfies(snippet -> {
                // The whole paragraph, both of its lines, and only that paragraph.
                assertThat(snippet.text()).isEqualTo(
                        "In the spring Julius Caesar crossed the Rubicon with a single legion, and the die was cast.");
                assertThat(snippet.highlighted()).contains("**Julius Caesar**");
                assertThat(snippet.highlights()).hasSize(1);
            });
        });
    }

    @Test
    void groupsPagesByBookAndCountsMatches() throws InvalidQueryException {
        SearchResponse response = search.search("rome", 0, 10, 5, 3, 1000);
        assertThat(response.totalBooks()).isEqualTo(2);
        assertThat(response.totalPages()).isEqualTo(3);
        BookHit plutarch = response.books().stream()
                .filter(b -> b.book().fileName().startsWith("Plutarch")).findFirst().orElseThrow();
        assertThat(plutarch.matchingPages()).isEqualTo(2);
        assertThat(plutarch.pages()).extracting(p -> p.page()).containsExactlyInAnyOrder(1, 2);

        BookListResponse books = search.searchBooks("rome", 0, 100);
        assertThat(books.totalBooks()).isEqualTo(2);
        assertThat(books.books()).extracting(b -> b.fileName())
                .containsExactlyInAnyOrder("Plutarch - Lives.pdf", "Gibbon - Decline and Fall.pdf");
    }

    @Test
    void joinsHyphenatedWordsAcrossLines() throws InvalidQueryException {
        SearchResponse response = search.search("caesar AND dictator", 0, 10, 5, 3, 1000);
        assertThat(response.books()).singleElement().satisfies(hit -> {
            assertThat(hit.pages()).singleElement().satisfies(page -> assertThat(page.page()).isEqualTo(3));
            Snippet snippet = hit.pages().getFirst().snippets().getFirst();
            assertThat(snippet.text()).isEqualTo("Later Caesar was named dictator for life.");
        });
    }

    @Test
    void supportsTitleQueriesAndBooleanOperators() throws InvalidQueryException {
        assertThat(search.searchBooks("title:gibbon AND emperors", 0, 10).books())
                .singleElement().satisfies(b -> assertThat(b.fileName()).startsWith("Gibbon"));
        assertThat(search.searchBooks("rubicon OR augustus", 0, 10).totalBooks()).isEqualTo(2);
        assertThat(search.searchBooks("rubicon AND augustus", 0, 10).totalBooks()).isZero();
        assertThatThrownBy(() -> search.search("\"unclosed", 0, 10, 5, 3, 1000))
                .isInstanceOf(InvalidQueryException.class);
    }

    @Test
    void returnsFullPageText() throws InvalidQueryException {
        String bookId = search.searchBooks("rubicon", 0, 1).books().getFirst().bookId();
        PageText page = search.page(bookId, 2).orElseThrow();
        assertThat(page.text()).isEqualTo("""
                In the spring Julius Caesar crossed the Rubicon with a single legion, and the die was cast.

                The senate fled from Rome when the news arrived.

                Nothing else of note happened that year.""");
        assertThat(search.page(bookId, 99)).isEmpty();
    }

    @Test
    void rescanIsIncremental() throws Exception {
        scanAndWait();
        IndexStatus unchanged = indexer.status();
        assertThat(unchanged.toIndex()).isZero();
        assertThat(unchanged.unchanged()).isEqualTo(3);

        Files.delete(secondLibrary.resolve("Gibbon - Decline and Fall.pdf"));
        writePdf(library.resolve("Suetonius.pdf"), List.of(List.of(List.of("Caesar was assassinated on the Ides of March."))));
        scanAndWait();

        IndexStatus status = indexer.status();
        assertThat(status.removed()).isEqualTo(1);
        assertThat(status.indexed()).isEqualTo(1);
        assertThat(search.searchBooks("augustus", 0, 10).totalBooks()).isZero();
        assertThat(search.searchBooks("caesar", 0, 10).totalBooks()).isEqualTo(2);
    }

    private void scanAndWait() {
        assertThat(indexer.startScan()).isTrue();
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (indexer.status().scanning()) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static BookhostProperties properties(Path indexPath, Path... folders) {
        return new BookhostProperties(
                new BookhostProperties.Library(List.of(folders)),
                new BookhostProperties.Index(indexPath, 16),
                new BookhostProperties.Indexing(2, false, 1),
                null);
    }

    /**
     * Writes a PDF: a list of pages, each a list of paragraphs, each a list of lines.
     * Paragraphs are separated by a bigger vertical gap and an indented first line, like in a book.
     */
    private static void writePdf(Path file, List<List<List<String>>> pages) throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.TIMES_ROMAN);
            for (List<List<String>> paragraphs : pages) {
                PDPage page = new PDPage();
                document.addPage(page);
                try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                    float y = 700;
                    for (List<String> lines : paragraphs) {
                        for (int i = 0; i < lines.size(); i++) {
                            content.beginText();
                            content.setFont(font, 12);
                            content.newLineAtOffset(i == 0 ? 92 : 72, y);
                            content.showText(lines.get(i));
                            content.endText();
                            y -= 14;
                        }
                        y -= 18;
                    }
                }
            }
            document.save(file.toFile());
        }
    }
}
