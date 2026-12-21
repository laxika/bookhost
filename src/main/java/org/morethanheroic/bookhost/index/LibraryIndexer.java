package org.morethanheroic.bookhost.index;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.annotation.PreDestroy;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.document.SortedDocValuesField;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.IndexableField;
import org.apache.lucene.index.LeafReader;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.BytesRef;
import org.morethanheroic.bookhost.config.BookhostProperties;
import org.morethanheroic.bookhost.index.PdfTextExtractor.ExtractedBook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Scans the configured library folders (recursively, every subfolder at any depth) and keeps the index in sync
 * with them, incrementally.
 * <p>
 * The unit of change detection is a <em>source</em>: a file on disk that is either a PDF or an archive
 * (RAR, ZIP, 7z) holding PDFs, possibly in folders and nested archives. New and changed sources (by size and
 * modification time) are (re)indexed, sources that disappeared are removed with all their books, and unchanged
 * sources are skipped without being opened. Failures are remembered, so they are not retried until the file
 * changes.
 * <p>
 * If Lucene closes the index writer during a scan (disk full, out of memory), the scan stops at once instead of
 * failing every remaining book, and reports why. The next scan reopens the index at its last commit, so once the
 * cause is fixed a rescan continues where the last commit left off.
 */
@Service
public class LibraryIndexer {

    private static final Logger log = LoggerFactory.getLogger(LibraryIndexer.class);
    private static final int MAX_RECENT_FAILURES = 100;
    private static final int MAX_ERROR_LENGTH = 500;
    private static final String ENTRY_SEPARATOR = "!/";

    private final BookhostProperties properties;
    private final LuceneIndex index;
    private final PdfTextExtractor extractor;
    private final ArchiveReader archiveReader;

    private final ExecutorService coordinator = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("library-scan").daemon(true).factory());
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    /** Set when the scan has to stop because the index can no longer be written. */
    private final AtomicReference<String> abortReason = new AtomicReference<>();
    private final AtomicReference<ScanState> state = new AtomicReference<>(ScanState.idle());
    private final List<IndexStatus.Failure> recentFailures = new ArrayList<>();

    public LibraryIndexer(BookhostProperties properties, LuceneIndex index, PdfTextExtractor extractor,
                          ArchiveReader archiveReader) {
        this.properties = properties;
        this.index = index;
        this.extractor = extractor;
        this.archiveReader = archiveReader;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void scanOnStartup() {
        if (properties.library().folders().isEmpty()) {
            log.warn("No library folders configured (bookhost.library.folders). Nothing will be indexed.");
            return;
        }
        if (properties.indexing().scanOnStartup()) {
            startScan();
        }
    }

    /**
     * Optional periodic rescan, configured with a cron expression in {@code bookhost.indexing.rescan-cron}.
     */
    @Scheduled(cron = "${bookhost.indexing.rescan-cron:-}")
    public void scheduledScan() {
        startScan();
    }

    /**
     * Starts a scan in the background.
     *
     * @return false if a scan is already running
     */
    public boolean startScan() {
        if (!running.compareAndSet(false, true)) {
            return false;
        }
        cancelRequested.set(false);
        abortReason.set(null);
        coordinator.submit(() -> {
            try {
                runScan();
            } catch (Throwable t) {
                log.error("Library scan failed", t);
                state.updateAndGet(s -> s.withError(t.toString()));
            } finally {
                state.updateAndGet(ScanState::finished);
                running.set(false);
            }
        });
        return true;
    }

    public void cancelScan() {
        if (running.get()) {
            cancelRequested.set(true);
        }
    }

    private boolean stopRequested() {
        return cancelRequested.get() || abortReason.get() != null;
    }

    /**
     * Stops the scan if Lucene has closed the index writer: every further write would fail, and the archives
     * could never be marked as done, so carrying on would only redo the same work on every scan.
     *
     * @return true if the writer is closed
     */
    private boolean stopIfWriterClosed() {
        Throwable failure = index.writerFailure();
        if (failure == null) {
            return false;
        }
        String reason = "The index could not be written and was closed (" + truncate(failure.toString())
                + "). Indexing stopped. Fix the cause (e.g. free disk space), then rescan: the index is reopened "
                + "at its last commit.";
        if (abortReason.compareAndSet(null, reason)) {
            log.error("The index writer was closed; stopping the scan", failure);
        }
        return true;
    }

    public IndexStatus status() {
        ScanState s = state.get();
        long books = index.withSearcher(searcher -> searcher.count(
                new TermQuery(new Term(IndexFields.TYPE, IndexFields.TYPE_BOOK))));
        long pages = index.withSearcher(searcher -> searcher.count(
                new TermQuery(new Term(IndexFields.TYPE, IndexFields.TYPE_PAGE))));
        List<IndexStatus.Failure> failures;
        synchronized (recentFailures) {
            failures = List.copyOf(recentFailures);
        }
        Counters c = s.counters;
        return new IndexStatus(
                running.get(),
                cancelRequested.get(),
                s.phase,
                s.startedAt,
                s.finishedAt,
                c.pdfFilesFound.get(),
                c.archivesFound.get(),
                c.toIndex.get(),
                c.processed.get(),
                c.indexed.get(),
                c.noText.get(),
                c.failed.get(),
                c.unchanged.get(),
                c.removed.get(),
                s.error,
                books,
                pages,
                properties.library().folders().stream().map(Path::toString).toList(),
                failures
        );
    }

    private void runScan() throws Exception {
        Counters counters = new Counters();
        Instant started = Instant.now();
        state.set(new ScanState("scanning folders", started, null, counters, null));
        synchronized (recentFailures) {
            recentFailures.clear();
        }
        if (index.reopenIfClosed()) {
            log.info("Reopened the index, which had been closed by an earlier error");
        }

        List<Path> missingRoots = new ArrayList<>();
        Map<String, SourceFile> found = findSources(missingRoots, counters);
        log.info("Found {} PDF files and {} archives in {} folder(s)", counters.pdfFilesFound.get(),
                counters.archivesFound.get(), properties.library().folders().size());

        state.updateAndGet(s -> s.withPhase("comparing with index"));
        Map<String, IndexedSource> indexed = loadIndexedSources();

        // Sources under a folder that is currently missing (e.g. an unplugged drive) are kept, not removed.
        int removedBooks = 0;
        for (Map.Entry<String, IndexedSource> entry : indexed.entrySet()) {
            if (!found.containsKey(entry.getKey())
                    && missingRoots.stream().noneMatch(root -> Path.of(entry.getKey()).startsWith(root))) {
                deleteSource(entry.getKey(), entry.getValue());
                removedBooks += entry.getValue().bookCount;
            }
        }
        counters.removed.set(removedBooks);
        if (removedBooks > 0) {
            log.info("Removed {} books that are no longer in the library", removedBooks);
        }

        List<SourceFile> toIndex = new ArrayList<>();
        for (SourceFile source : found.values()) {
            IndexedSource existing = indexed.get(source.key());
            if (existing == null || existing.lastModified != source.lastModified || existing.size != source.size
                    || existing.archive != source.archive) {
                if (existing != null) {
                    deleteSource(source.key(), existing);
                }
                toIndex.add(source);
            }
        }
        counters.toIndex.set(toIndex.size());
        counters.unchanged.set(found.size() - toIndex.size());
        log.info("{} files to index, {} unchanged", toIndex.size(), found.size() - toIndex.size());

        state.updateAndGet(s -> s.withPhase("indexing"));
        indexAll(toIndex, counters);

        String aborted = abortReason.get();
        if (aborted != null) {
            // Nothing can be committed: the books written since the last commit are lost and are redone next scan.
            log.error("Library scan stopped after {}: {}", Duration.between(started, Instant.now()), aborted);
            state.updateAndGet(s -> s.withError(aborted));
            return;
        }

        state.updateAndGet(s -> s.withPhase("committing"));
        index.commitAndRefresh();

        Duration took = Duration.between(started, Instant.now());
        log.info("Library scan finished in {}: {} books indexed, {} without text, {} failed, {} removed, "
                        + "{} files unchanged{}",
                took, counters.indexed.get(), counters.noText.get(), counters.failed.get(),
                counters.removed.get(), counters.unchanged.get(), cancelRequested.get() ? " (cancelled)" : "");
    }

    private void deleteSource(String key, IndexedSource source) throws IOException {
        if (source.archive) {
            index.writer().deleteDocuments(new Term(IndexFields.SOURCE_FILE, key));
        } else {
            index.writer().deleteDocuments(new Term(IndexFields.BOOK_ID, source.bookId));
        }
    }

    private void indexAll(List<SourceFile> sources, Counters counters) throws InterruptedException {
        if (sources.isEmpty()) {
            return;
        }
        int threads = properties.indexing().effectiveThreads();
        ProgressTracker progress = new ProgressTracker(counters, Math.max(1, properties.indexing().commitEvery()));
        ExecutorService pdfWorkers = Executors.newFixedThreadPool(threads,
                Thread.ofPlatform().name("pdf-indexer-", 0).factory());
        // Archives are unpacked on their own threads; each hands its PDFs to the PDF workers. The semaphore
        // bounds how many extracted PDFs wait on disk at a time.
        ExecutorService archiveWorkers = Executors.newFixedThreadPool(Math.max(1, threads / 4),
                Thread.ofPlatform().name("archive-reader-", 0).factory());
        Semaphore extractedPdfs = new Semaphore(threads * 2);
        try {
            for (SourceFile source : sources) {
                ExecutorService target = source.archive ? archiveWorkers : pdfWorkers;
                target.submit(() -> {
                    if (stopRequested()) {
                        return;
                    }
                    try {
                        if (source.archive) {
                            indexArchive(source, pdfWorkers, extractedPdfs, counters, progress);
                        } else {
                            indexBook(BookSource.plain(source), source.path, counters);
                            progress.bookDone();
                        }
                    } catch (Throwable t) {
                        if (!stopIfWriterClosed()) {
                            log.error("Unexpected error while indexing {}", source.path, t);
                            recordFailure(source.path.toString(), t.toString());
                        }
                    }
                    counters.processed.incrementAndGet();
                });
            }
        } finally {
            // Archive workers first: they are the ones still submitting work to the PDF workers.
            awaitShutdown(archiveWorkers);
            awaitShutdown(pdfWorkers);
        }
    }

    private void indexArchive(SourceFile archive, ExecutorService pdfWorkers, Semaphore extractedPdfs,
                              Counters counters, ProgressTracker progress) throws IOException, InterruptedException {
        List<Future<?>> books = new ArrayList<>();
        AtomicInteger pdfCount = new AtomicInteger();
        String error = null;
        try {
            archiveReader.forEachPdf(archive.path, new ArchiveReader.PdfVisitor() {
                @Override
                public boolean visit(List<String> entryChain, Path pdf) throws IOException {
                    if (stopRequested()) {
                        throw new IOException("Scan stopped");
                    }
                    pdfCount.incrementAndGet();
                    try {
                        extractedPdfs.acquire();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted", e);
                    }
                    BookSource book = BookSource.inArchive(archive, entryChain);
                    books.add(pdfWorkers.submit(() -> {
                        try {
                            indexBook(book, pdf, counters);
                            progress.bookDone();
                        } finally {
                            extractedPdfs.release();
                            deleteQuietly(pdf);
                        }
                    }));
                    return true;
                }

                @Override
                public void failed(List<String> entryChain, String message) {
                    pdfCount.incrementAndGet();
                    BookSource book = BookSource.inArchive(archive, entryChain);
                    writeBook(book, null, IndexFields.STATUS_FAILED, message, counters);
                    recordFailure(book.displayPath, message);
                }
            });
        } catch (IOException | RuntimeException e) {
            error = truncate(e.toString());
        }

        for (Future<?> book : books) {
            try {
                book.get();
            } catch (ExecutionException e) {
                if (!stopIfWriterClosed()) {
                    log.error("Failed to index a book from {}", archive.path, e.getCause());
                }
            }
        }
        if (stopRequested()) {
            // No archive document: the archive counts as unprocessed and is redone (from scratch) next scan.
            return;
        }
        if (error != null) {
            log.warn("Failed to read archive {}: {}", archive.path, error);
            recordFailure(archive.path.toString(), error);
        }
        // Written after all its books, so an archive is only ever marked done once its books are in the index.
        index.writer().addDocument(archiveDocument(archive, pdfCount.get(), error));
    }

    private void indexBook(BookSource source, Path pdf, Counters counters) {
        String status;
        String error = null;
        ExtractedBook book = null;
        try {
            book = extractor.extract(pdf);
            status = book.hasText() ? IndexFields.STATUS_OK : IndexFields.STATUS_NO_TEXT;
        } catch (Exception | StackOverflowError e) {
            status = IndexFields.STATUS_FAILED;
            error = truncate(e.toString());
            log.warn("Failed to extract {}: {}", source.displayPath, error);
            recordFailure(source.displayPath, error);
        }
        writeBook(source, book, status, error, counters);
    }

    private void writeBook(BookSource source, ExtractedBook book, String status, String error, Counters counters) {
        try {
            List<Document> documents = new ArrayList<>();
            if (book != null) {
                String searchableTitle = joinNonNull(source.searchableName(), book.title());
                List<String> pages = book.pages();
                for (int i = 0; i < pages.size(); i++) {
                    String text = pages.get(i);
                    if (!text.isBlank()) {
                        documents.add(pageDocument(source, i + 1, text, searchableTitle, book.author()));
                    }
                }
            }
            // The book document goes last in the block, so it is only visible together with its pages.
            documents.add(bookDocument(source, book, status, error));

            index.writer().deleteDocuments(new Term(IndexFields.BOOK_ID, source.bookId));
            index.writer().addDocuments(documents);
        } catch (IOException | RuntimeException e) {
            if (!stopIfWriterClosed()) {
                log.error("Failed to write {} to the index", source.displayPath, e);
                counters.failed.incrementAndGet();
            }
            return;
        }

        switch (status) {
            case IndexFields.STATUS_OK -> counters.indexed.incrementAndGet();
            case IndexFields.STATUS_NO_TEXT -> counters.noText.incrementAndGet();
            default -> counters.failed.incrementAndGet();
        }
    }

    private static Document pageDocument(BookSource source, int page, String text, String title, String author) {
        Document doc = new Document();
        doc.add(new StringField(IndexFields.TYPE, IndexFields.TYPE_PAGE, Field.Store.NO));
        doc.add(new StringField(IndexFields.BOOK_ID, source.bookId, Field.Store.YES));
        doc.add(new SortedDocValuesField(IndexFields.BOOK_ID, new BytesRef(source.bookId)));
        doc.add(new StringField(IndexFields.SOURCE_FILE, source.sourceKey, Field.Store.NO));
        doc.add(new IntPoint(IndexFields.PAGE, page));
        doc.add(new StoredField(IndexFields.PAGE, page));
        doc.add(new TextField(IndexFields.CONTENT, text, Field.Store.YES));
        // Indexed (not stored) on every page too, so "title:caesar AND rubicon" style queries work.
        doc.add(new TextField(IndexFields.TITLE, title, Field.Store.NO));
        if (author != null) {
            doc.add(new TextField(IndexFields.AUTHOR, author, Field.Store.NO));
        }
        return doc;
    }

    private static Document bookDocument(BookSource source, ExtractedBook book, String status, String error) {
        Document doc = new Document();
        doc.add(new StringField(IndexFields.TYPE, IndexFields.TYPE_BOOK, Field.Store.NO));
        doc.add(new StringField(IndexFields.BOOK_ID, source.bookId, Field.Store.YES));
        // Lucene requires the same schema for a field in every document, pages have doc values on bookId.
        doc.add(new SortedDocValuesField(IndexFields.BOOK_ID, new BytesRef(source.bookId)));
        doc.add(new StringField(IndexFields.SOURCE_FILE, source.sourceKey, Field.Store.YES));
        for (String entry : source.entryChain) {
            doc.add(new StoredField(IndexFields.ENTRY, entry));
        }
        doc.add(new StoredField(IndexFields.PATH, source.displayPath));
        doc.add(new StoredField(IndexFields.FILE_NAME, source.fileName()));
        doc.add(new TextField(IndexFields.TITLE, source.searchableName(), Field.Store.NO));
        doc.add(new StoredField(IndexFields.LAST_MODIFIED, source.lastModified));
        doc.add(new StoredField(IndexFields.FILE_SIZE, source.size));
        doc.add(new StringField(IndexFields.STATUS, status, Field.Store.YES));
        if (error != null) {
            doc.add(new StoredField(IndexFields.ERROR, error));
        }
        if (book != null) {
            doc.add(new StoredField(IndexFields.PAGE_COUNT, book.pageCount()));
            if (book.title() != null) {
                doc.add(new TextField(IndexFields.TITLE, book.title(), Field.Store.YES));
            }
            if (book.author() != null) {
                doc.add(new TextField(IndexFields.AUTHOR, book.author(), Field.Store.YES));
            }
        }
        return doc;
    }

    private static Document archiveDocument(SourceFile archive, int pdfCount, String error) {
        String id = bookId(archive.key());
        Document doc = new Document();
        doc.add(new StringField(IndexFields.TYPE, IndexFields.TYPE_ARCHIVE, Field.Store.NO));
        doc.add(new StringField(IndexFields.BOOK_ID, id, Field.Store.YES));
        doc.add(new SortedDocValuesField(IndexFields.BOOK_ID, new BytesRef(id)));
        doc.add(new StringField(IndexFields.SOURCE_FILE, archive.key(), Field.Store.YES));
        doc.add(new StoredField(IndexFields.PATH, archive.key()));
        doc.add(new StoredField(IndexFields.FILE_NAME, archive.path.getFileName().toString()));
        doc.add(new StoredField(IndexFields.LAST_MODIFIED, archive.lastModified));
        doc.add(new StoredField(IndexFields.FILE_SIZE, archive.size));
        doc.add(new StoredField(IndexFields.PDF_COUNT, pdfCount));
        doc.add(new StringField(IndexFields.STATUS, error == null ? IndexFields.STATUS_OK : IndexFields.STATUS_FAILED,
                Field.Store.YES));
        if (error != null) {
            doc.add(new StoredField(IndexFields.ERROR, error));
        }
        return doc;
    }

    /**
     * Walks every library folder recursively (all subfolders, any depth) and collects PDFs and archives.
     */
    private Map<String, SourceFile> findSources(List<Path> missingRoots, Counters counters) throws IOException {
        Map<String, SourceFile> result = new HashMap<>();
        for (Path folder : properties.library().folders()) {
            Path root = folder.toAbsolutePath().normalize();
            if (!Files.isDirectory(root)) {
                log.warn("Library folder {} does not exist or is not a directory, skipping", root);
                missingRoots.add(root);
                continue;
            }
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (stopRequested()) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (!attrs.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = file.getFileName().toString();
                    boolean pdf = ArchiveReader.isPdf(name);
                    boolean archive = !pdf && ArchiveReader.isArchive(name);
                    if (pdf || archive) {
                        SourceFile source = new SourceFile(file.toAbsolutePath().normalize(),
                                attrs.lastModifiedTime().toMillis(), attrs.size(), archive);
                        result.put(source.key(), source);
                        (archive ? counters.archivesFound : counters.pdfFilesFound).incrementAndGet();
                        if (result.size() % 10_000 == 0) {
                            log.info("Found {} PDF and archive files so far", result.size());
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    log.warn("Cannot read {}: {}", file, exc.toString());
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        return result;
    }

    /**
     * What the index knows about each source file: plain PDFs from their book document, archives from their
     * archive document. (Books inside archives are covered by their archive's document.)
     */
    private Map<String, IndexedSource> loadIndexedSources() {
        return index.withSearcher(searcher -> {
            Map<String, IndexedSource> result = new HashMap<>();
            Set<String> fields = Set.of(IndexFields.BOOK_ID, IndexFields.PATH, IndexFields.SOURCE_FILE,
                    IndexFields.ENTRY, IndexFields.LAST_MODIFIED, IndexFields.FILE_SIZE, IndexFields.PDF_COUNT);
            for (LeafReaderContext leaf : searcher.getIndexReader().leaves()) {
                LeafReader reader = leaf.reader();
                Bits liveDocs = reader.getLiveDocs();
                StoredFields storedFields = reader.storedFields();
                for (String type : List.of(IndexFields.TYPE_BOOK, IndexFields.TYPE_ARCHIVE)) {
                    PostingsEnum postings = reader.postings(new Term(IndexFields.TYPE, type), PostingsEnum.NONE);
                    if (postings == null) {
                        continue;
                    }
                    for (int doc = postings.nextDoc(); doc != DocIdSetIterator.NO_MORE_DOCS; doc = postings.nextDoc()) {
                        if (liveDocs != null && !liveDocs.get(doc)) {
                            continue;
                        }
                        Document document = storedFields.document(doc, fields);
                        boolean archive = type.equals(IndexFields.TYPE_ARCHIVE);
                        if (!archive && document.getField(IndexFields.ENTRY) != null) {
                            continue;
                        }
                        String key = document.get(IndexFields.SOURCE_FILE) != null
                                ? document.get(IndexFields.SOURCE_FILE) : document.get(IndexFields.PATH);
                        IndexableField pdfCount = document.getField(IndexFields.PDF_COUNT);
                        result.put(key, new IndexedSource(
                                document.getField(IndexFields.LAST_MODIFIED).numericValue().longValue(),
                                document.getField(IndexFields.FILE_SIZE).numericValue().longValue(),
                                archive,
                                document.get(IndexFields.BOOK_ID),
                                archive ? (pdfCount == null ? 0 : pdfCount.numericValue().intValue()) : 1));
                    }
                }
            }
            return result;
        });
    }

    private void recordFailure(String path, String error) {
        synchronized (recentFailures) {
            if (recentFailures.size() >= MAX_RECENT_FAILURES) {
                recentFailures.removeFirst();
            }
            recentFailures.add(new IndexStatus.Failure(path, truncate(error)));
        }
    }

    /**
     * Stable id of a book: derived from its path (for books in archives, the archive path plus entry chain),
     * so the same file always maps to the same id.
     */
    static String bookId(String path) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(path.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 10);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String withoutExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String joinNonNull(String a, String b) {
        return b == null ? a : a + " " + b;
    }

    private static String truncate(String value) {
        return value.length() <= MAX_ERROR_LENGTH ? value : value.substring(0, MAX_ERROR_LENGTH) + "...";
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("Cannot delete temporary file {}", file);
        }
    }

    private static void awaitShutdown(ExecutorService executor) throws InterruptedException {
        executor.shutdown();
        while (!executor.awaitTermination(1, TimeUnit.MINUTES)) {
            log.debug("Waiting for indexing threads to finish");
        }
    }

    @PreDestroy
    public void shutdown() throws InterruptedException {
        cancelRequested.set(true);
        coordinator.shutdown();
        if (!coordinator.awaitTermination(2, TimeUnit.MINUTES)) {
            log.warn("Library scan did not stop in time");
        }
    }

    /**
     * A PDF or archive file on disk.
     */
    private record SourceFile(Path path, long lastModified, long size, boolean archive) {

        String key() {
            return path.toString();
        }
    }

    /**
     * Where a book comes from: a PDF file, or a PDF inside an archive (possibly nested).
     */
    private record BookSource(String bookId, String displayPath, String sourceKey, List<String> entryChain,
                              String archiveName, long lastModified, long size) {

        static BookSource plain(SourceFile file) {
            return new BookSource(LibraryIndexer.bookId(file.key()), file.key(), file.key(), List.of(), null,
                    file.lastModified, file.size);
        }

        static BookSource inArchive(SourceFile archive, List<String> entryChain) {
            String displayPath = archive.key() + ENTRY_SEPARATOR + String.join(ENTRY_SEPARATOR, entryChain);
            return new BookSource(LibraryIndexer.bookId(displayPath), displayPath, archive.key(), entryChain,
                    archive.path.getFileName().toString(), archive.lastModified, archive.size);
        }

        String fileName() {
            String last = entryChain.isEmpty() ? displayPath : entryChain.getLast();
            return Path.of(last.replace(ENTRY_SEPARATOR, "/")).getFileName().toString();
        }

        /**
         * The words of the file name (and of the archive name) that title: queries match.
         */
        String searchableName() {
            String name = withoutExtension(fileName());
            return archiveName == null ? name : name + " " + withoutExtension(archiveName);
        }
    }

    private record IndexedSource(long lastModified, long size, boolean archive, String bookId, int bookCount) {
    }

    /**
     * Commits every {@code commitEvery} books and logs progress.
     */
    private final class ProgressTracker {
        private final Counters counters;
        private final int commitEvery;
        private final AtomicInteger books = new AtomicInteger();
        private final Instant started = Instant.now();

        ProgressTracker(Counters counters, int commitEvery) {
            this.counters = counters;
            this.commitEvery = commitEvery;
        }

        void bookDone() {
            int done = books.incrementAndGet();
            if (done % commitEvery == 0) {
                try {
                    index.commitAndRefresh();
                } catch (RuntimeException e) {
                    if (stopIfWriterClosed()) {
                        return;
                    }
                    throw e;
                }
                double seconds = Math.max(1, Duration.between(started, Instant.now()).toSeconds());
                log.info("Indexed {} books ({} books/s), {}/{} files done", done,
                        String.format(Locale.ROOT, "%.1f", done / seconds),
                        counters.processed.get(), counters.toIndex.get());
            }
        }
    }

    private static final class Counters {
        final AtomicInteger pdfFilesFound = new AtomicInteger();
        final AtomicInteger archivesFound = new AtomicInteger();
        final AtomicInteger toIndex = new AtomicInteger();
        final AtomicInteger processed = new AtomicInteger();
        final AtomicInteger indexed = new AtomicInteger();
        final AtomicInteger noText = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();
        final AtomicInteger unchanged = new AtomicInteger();
        final AtomicInteger removed = new AtomicInteger();
    }

    private record ScanState(String phase, Instant startedAt, Instant finishedAt, Counters counters, String error) {

        static ScanState idle() {
            return new ScanState("idle", null, null, new Counters(), null);
        }

        ScanState withPhase(String newPhase) {
            return new ScanState(newPhase, startedAt, finishedAt, counters, error);
        }

        ScanState withError(String newError) {
            return new ScanState(phase, startedAt, finishedAt, counters, newError);
        }

        ScanState finished() {
            return new ScanState("idle", startedAt, Instant.now(), counters, error);
        }
    }
}
