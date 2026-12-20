package org.morethanheroic.bookhost;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
import org.morethanheroic.bookhost.search.SearchModels.BookInfo;
import org.morethanheroic.bookhost.search.SearchModels.BookMatch;
import org.morethanheroic.bookhost.search.SearchService;
import org.morethanheroic.bookhost.web.PdfFileResolver;

class ArchiveIndexingTest {

    @TempDir
    Path temp;

    private Path library;
    private LuceneIndex index;
    private LibraryIndexer indexer;
    private SearchService search;
    private PdfFileResolver pdfFiles;

    @BeforeEach
    void setUp() throws IOException {
        library = temp.resolve("library");

        // A PDF deep in nested folders.
        TestFiles.write(library.resolve("a/b/c/d/Deep.pdf"), TestFiles.pdf("The deepest folder holds Suetonius."));

        // A RAR5 archive with PDFs in folders, a non-PDF file, a nested RAR and a nested ZIP.
        Map<String, byte[]> inner = new LinkedHashMap<>();
        inner.put("deep/inside/Tacitus.pdf", TestFiles.pdf("Tacitus wrote the Annals of imperial Rome."));
        Map<String, byte[]> rar = new LinkedHashMap<>();
        rar.put("Ancient/Rome/Livy.pdf", TestFiles.pdf("Livy tells how Hannibal crossed the Alps."));
        rar.put("Ancient/Greece/Herodotus.pdf", TestFiles.pdf("Herodotus describes the battle of Marathon."));
        rar.put("Ancient/readme.txt", "not a book".getBytes());
        rar.put("more/inner.rar", TestFiles.rar5(inner));
        rar.put("more/extra.zip", TestFiles.zip(Map.of("Polybius.pdf", TestFiles.pdf("Polybius saw Carthage fall."))));
        TestFiles.write(library.resolve("archives/Classics.rar"), TestFiles.rar5(rar));

        // A plain ZIP, and a corrupt RAR.
        TestFiles.write(library.resolve("zips/Medieval.zip"),
                TestFiles.zip(Map.of("Bede/History.pdf", TestFiles.pdf("Bede wrote of the English church."))));
        TestFiles.write(library.resolve("broken/Broken.rar"), "Rar!\u001a\u0007\u0001\u0000garbage".getBytes());

        BookhostProperties properties = new BookhostProperties(
                new BookhostProperties.Library(List.of(library)),
                new BookhostProperties.Index(temp.resolve("index"), 16),
                new BookhostProperties.Indexing(2, false, 1),
                new BookhostProperties.ArchiveCache(temp.resolve("cache"), 100));
        ArchiveReader archiveReader = new ArchiveReader();
        index = new LuceneIndex(properties);
        indexer = new LibraryIndexer(properties, index, new PdfTextExtractor(), archiveReader);
        search = new SearchService(index);
        pdfFiles = new PdfFileResolver(archiveReader, properties);
        scanAndWait();
    }

    @AfterEach
    void tearDown() throws Exception {
        indexer.shutdown();
        index.close();
    }

    @Test
    void findsPdfsInDeepFoldersArchivesArchiveFoldersAndNestedArchives() throws Exception {
        IndexStatus status = indexer.status();
        assertThat(status.pdfFilesFound()).isEqualTo(1);
        assertThat(status.archivesFound()).isEqualTo(3);
        // Deep.pdf, the 4 PDFs of Classics.rar (2 in folders, 1 in a nested RAR, 1 in a nested ZIP), Bede.
        assertThat(status.indexed()).isEqualTo(6);
        assertThat(status.booksInIndex()).isEqualTo(6);

        assertThat(fileOf("suetonius")).isEqualTo("Deep.pdf");
        assertThat(fileOf("hannibal")).isEqualTo("Livy.pdf");
        assertThat(fileOf("marathon")).isEqualTo("Herodotus.pdf");
        assertThat(fileOf("annals")).isEqualTo("Tacitus.pdf");
        assertThat(fileOf("carthage")).isEqualTo("Polybius.pdf");
        assertThat(fileOf("bede")).isEqualTo("History.pdf");

        BookInfo tacitus = book("annals");
        Path archive = library.resolve("archives/Classics.rar").toAbsolutePath().normalize();
        assertThat(tacitus.archive()).isEqualTo(archive.toString());
        assertThat(tacitus.archiveEntry()).containsExactly("more/inner.rar", "deep/inside/Tacitus.pdf");
        assertThat(tacitus.path()).isEqualTo(archive + "!/more/inner.rar!/deep/inside/Tacitus.pdf");

        // title: matches the PDF's file name and the name of the archive it is in.
        assertThat(search.searchBooks("title:classics", 0, 10).totalBooks()).isEqualTo(4);
        assertThat(search.searchBooks("title:livy", 0, 10).totalBooks()).isEqualTo(1);
    }

    @Test
    void recordsArchivesThatCannotBeRead() {
        assertThat(indexer.status().recentFailures())
                .anySatisfy(failure -> assertThat(failure.path()).endsWith("Broken.rar"));
        assertThat(search.booksWithStatus("failed", 10))
                .anySatisfy(book -> assertThat(book.fileName()).isEqualTo("Broken.rar"));
    }

    @Test
    void servesPdfsFromInsideArchives() throws Exception {
        Path file = pdfFiles.resolve(book("annals"));
        assertThat(file).isNotNull();
        assertThat(new String(Files.readAllBytes(file), 0, 5)).isEqualTo("%PDF-");
        assertThat(new PdfTextExtractor().extract(file).pages().getFirst()).contains("Annals of imperial Rome");
        // Second time it comes from the cache.
        assertThat(pdfFiles.resolve(book("annals"))).isEqualTo(file);
        assertThat(pdfFiles.resolve(book("suetonius"))).isEqualTo(library.resolve("a/b/c/d/Deep.pdf").toAbsolutePath().normalize());
    }

    @Test
    void rescansArchivesOnlyWhenTheyChange() throws Exception {
        scanAndWait();
        IndexStatus unchanged = indexer.status();
        assertThat(unchanged.toIndex()).isZero();
        assertThat(unchanged.unchanged()).isEqualTo(4);

        // Replace the ZIP's book with another one.
        Path zip = library.resolve("zips/Medieval.zip");
        TestFiles.write(zip, TestFiles.zip(Map.of("Einhard.pdf", TestFiles.pdf("Einhard wrote the life of Charlemagne."))));
        Files.setLastModifiedTime(zip, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        // Remove the big archive entirely.
        Files.delete(library.resolve("archives/Classics.rar"));
        scanAndWait();

        IndexStatus status = indexer.status();
        assertThat(status.toIndex()).isEqualTo(1);
        assertThat(status.removed()).isEqualTo(4); // the books of Classics.rar; the changed ZIP is reindexed
        assertThat(search.searchBooks("bede", 0, 10).totalBooks()).isZero();
        assertThat(search.searchBooks("hannibal OR annals OR carthage", 0, 10).totalBooks()).isZero();
        assertThat(fileOf("charlemagne")).isEqualTo("Einhard.pdf");
        assertThat(status.booksInIndex()).isEqualTo(2); // Deep.pdf and Einhard.pdf
    }

    @Test
    void recognisesArchiveNamesAndMultiVolumeSets() {
        assertThat(ArchiveReader.isArchive("Books.RAR")).isTrue();
        assertThat(ArchiveReader.isArchive("books.zip")).isTrue();
        assertThat(ArchiveReader.isArchive("books.7z")).isTrue();
        assertThat(ArchiveReader.isArchive("set.part1.rar")).isTrue();
        assertThat(ArchiveReader.isArchive("set.part01.rar")).isTrue();
        assertThat(ArchiveReader.isArchive("set.part2.rar")).isFalse();
        assertThat(ArchiveReader.isArchive("set.part10.rar")).isFalse();
        assertThat(ArchiveReader.isArchive("set.r00")).isFalse();
        assertThat(ArchiveReader.isArchive("book.pdf")).isFalse();
    }

    private String fileOf(String query) throws Exception {
        List<BookMatch> books = search.searchBooks(query, 0, 10).books();
        assertThat(books).as("books matching %s", query).hasSize(1);
        return books.getFirst().fileName();
    }

    private BookInfo book(String query) throws Exception {
        return search.book(search.searchBooks(query, 0, 1).books().getFirst().bookId()).orElseThrow();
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
