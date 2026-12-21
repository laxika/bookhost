package org.morethanheroic.bookhost;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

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
import org.morethanheroic.bookhost.search.SearchService;

/**
 * Lucene closes the index writer for good after a tragic error such as a full disk. A scan must then stop
 * instead of failing every remaining book, and the next scan must reopen the index and carry on.
 */
class IndexWriterRecoveryTest {

    @TempDir
    Path temp;

    private Path library;
    private LuceneIndex index;
    private LibraryIndexer indexer;
    private SearchService search;
    /** When set, the next extraction closes the index writer, like a tragic error in Lucene would. */
    private final AtomicBoolean closeWriterOnNextBook = new AtomicBoolean();

    @BeforeEach
    void setUp() throws IOException {
        library = temp.resolve("library");
        TestFiles.write(library.resolve("Livy.pdf"), TestFiles.pdf("Livy tells how Hannibal crossed the Alps."));
        TestFiles.write(library.resolve("Tacitus.pdf"), TestFiles.pdf("Tacitus wrote the Annals."));
        TestFiles.write(library.resolve("Polybius.pdf"), TestFiles.pdf("Polybius saw Carthage fall."));
        TestFiles.write(library.resolve("Greeks.zip"), TestFiles.zip(Map.of(
                "Herodotus.pdf", TestFiles.pdf("Herodotus describes Marathon."),
                "Thucydides.pdf", TestFiles.pdf("Thucydides describes the plague of Athens."))));

        BookhostProperties properties = new BookhostProperties(
                new BookhostProperties.Library(List.of(library)),
                new BookhostProperties.Index(temp.resolve("index"), 16),
                new BookhostProperties.Indexing(1, false, 1),
                new BookhostProperties.ArchiveCache(temp.resolve("cache"), 100));
        index = new LuceneIndex(properties);
        PdfTextExtractor extractor = new PdfTextExtractor() {
            @Override
            public ExtractedBook extract(Path file) throws IOException {
                if (closeWriterOnNextBook.getAndSet(false)) {
                    index.writer().rollback();
                }
                return super.extract(file);
            }
        };
        indexer = new LibraryIndexer(properties, index, extractor, new ArchiveReader());
        search = new SearchService(index);
    }

    @AfterEach
    void tearDown() throws Exception {
        indexer.shutdown();
        index.close();
    }

    @Test
    void stopsTheScanWhenTheWriterIsClosedAndRecoversOnTheNextScan() throws Exception {
        closeWriterOnNextBook.set(true);
        scanAndWait();

        IndexStatus stopped = indexer.status();
        assertThat(stopped.lastError()).contains("Indexing stopped");
        assertThat(stopped.processed()).isLessThan(stopped.toIndex());
        assertThat(stopped.indexed()).isZero();
        assertThat(stopped.failed()).isZero();
        assertThat(index.writerFailure()).isNotNull();

        scanAndWait();

        IndexStatus recovered = indexer.status();
        assertThat(recovered.lastError()).isNull();
        assertThat(recovered.indexed()).isEqualTo(5);
        assertThat(recovered.booksInIndex()).isEqualTo(5);
        assertThat(index.writerFailure()).isNull();
        assertThat(search.searchBooks("plague", 0, 10).totalBooks()).isEqualTo(1);

        // Every source got marked as done, so nothing is redone.
        scanAndWait();
        assertThat(indexer.status().toIndex()).isZero();
        assertThat(indexer.status().unchanged()).isEqualTo(4);
    }

    @Test
    void reopensAWriterThatWasClosedBetweenScans() throws Exception {
        scanAndWait();
        assertThat(indexer.status().booksInIndex()).isEqualTo(5);

        index.writer().rollback();
        TestFiles.write(library.resolve("Suetonius.pdf"), TestFiles.pdf("Suetonius wrote the Twelve Caesars."));
        scanAndWait();

        IndexStatus status = indexer.status();
        assertThat(status.lastError()).isNull();
        assertThat(status.toIndex()).isEqualTo(1);
        assertThat(status.unchanged()).isEqualTo(4);
        assertThat(status.booksInIndex()).isEqualTo(6);
        assertThat(search.searchBooks("caesars", 0, 10).totalBooks()).isEqualTo(1);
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
}
