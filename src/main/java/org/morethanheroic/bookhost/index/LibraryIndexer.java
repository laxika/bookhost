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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
import org.apache.lucene.index.LeafReader;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.DocIdSetIterator;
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
 * Scans the configured library folders and keeps the index in sync with them, incrementally:
 * new and changed PDFs (by size and modification time) are (re)indexed, PDFs that disappeared are removed,
 * unchanged ones are skipped. PDFs that fail to parse are remembered, so they are not retried until they change.
 */
@Service
public class LibraryIndexer {

    private static final Logger log = LoggerFactory.getLogger(LibraryIndexer.class);
    private static final int MAX_RECENT_FAILURES = 100;
    private static final int MAX_ERROR_LENGTH = 500;

    private final BookhostProperties properties;
    private final LuceneIndex index;
    private final PdfTextExtractor extractor;

    private final ExecutorService coordinator = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("library-scan").daemon(true).factory());
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private final AtomicReference<ScanState> state = new AtomicReference<>(ScanState.idle());
    private final List<IndexStatus.Failure> recentFailures = new ArrayList<>();

    public LibraryIndexer(BookhostProperties properties, LuceneIndex index, PdfTextExtractor extractor) {
        this.properties = properties;
        this.index = index;
        this.extractor = extractor;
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

    public IndexStatus status() {
        ScanState s = state.get();
        long books = index.withSearcher(searcher -> searcher.count(
                new org.apache.lucene.search.TermQuery(new Term(IndexFields.TYPE, IndexFields.TYPE_BOOK))));
        long pages = index.withSearcher(searcher -> searcher.count(
                new org.apache.lucene.search.TermQuery(new Term(IndexFields.TYPE, IndexFields.TYPE_PAGE))));
        List<IndexStatus.Failure> failures;
        synchronized (recentFailures) {
            failures = List.copyOf(recentFailures);
        }
        return new IndexStatus(
                running.get(),
                cancelRequested.get(),
                s.phase,
                s.startedAt,
                s.finishedAt,
                s.counters.filesFound.get(),
                s.counters.toIndex.get(),
                s.counters.processed.get(),
                s.counters.indexed.get(),
                s.counters.noText.get(),
                s.counters.failed.get(),
                s.counters.unchanged.get(),
                s.counters.removed.get(),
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

        List<Path> missingRoots = new ArrayList<>();
        Map<String, FileInfo> found = findPdfs(missingRoots);
        counters.filesFound.set(found.size());
        log.info("Found {} PDF files in {} folder(s)", found.size(), properties.library().folders().size());

        state.updateAndGet(s -> s.withPhase("comparing with index"));
        Map<String, IndexedBook> indexed = loadIndexedBooks();

        // Books under a folder that is currently missing (e.g. an unplugged drive) are kept, not removed.
        List<String> removed = indexed.entrySet().stream()
                .filter(e -> !found.containsKey(e.getKey()))
                .filter(e -> missingRoots.stream().noneMatch(root -> Path.of(e.getValue().path).startsWith(root)))
                .map(Map.Entry::getKey)
                .toList();
        for (String bookId : removed) {
            index.writer().deleteDocuments(new Term(IndexFields.BOOK_ID, bookId));
        }
        counters.removed.set(removed.size());
        if (!removed.isEmpty()) {
            log.info("Removed {} books that are no longer in the library", removed.size());
        }

        List<FileInfo> toIndex = new ArrayList<>();
        for (Map.Entry<String, FileInfo> entry : found.entrySet()) {
            IndexedBook existing = indexed.get(entry.getKey());
            FileInfo file = entry.getValue();
            if (existing == null || existing.lastModified != file.lastModified || existing.size != file.size) {
                toIndex.add(file);
            }
        }
        counters.toIndex.set(toIndex.size());
        counters.unchanged.set(found.size() - toIndex.size());
        log.info("{} books to index, {} unchanged", toIndex.size(), found.size() - toIndex.size());

        state.updateAndGet(s -> s.withPhase("indexing"));
        indexAll(toIndex, counters);

        state.updateAndGet(s -> s.withPhase("committing"));
        index.commitAndRefresh();

        Duration took = Duration.between(started, Instant.now());
        log.info("Library scan finished in {}: {} indexed, {} without text, {} failed, {} removed, {} unchanged{}",
                took, counters.indexed.get(), counters.noText.get(), counters.failed.get(),
                counters.removed.get(), counters.unchanged.get(), cancelRequested.get() ? " (cancelled)" : "");
    }

    private void indexAll(List<FileInfo> files, Counters counters) throws InterruptedException {
        if (files.isEmpty()) {
            return;
        }
        int threads = properties.indexing().effectiveThreads();
        int commitEvery = Math.max(1, properties.indexing().commitEvery());
        Instant started = Instant.now();
        ExecutorService workers = Executors.newFixedThreadPool(threads,
                Thread.ofPlatform().name("pdf-indexer-", 0).factory());
        try {
            for (FileInfo file : files) {
                workers.submit(() -> {
                    if (cancelRequested.get()) {
                        return;
                    }
                    try {
                        indexBook(file, counters);
                    } catch (Throwable t) {
                        log.error("Unexpected error while indexing {}", file.path, t);
                        counters.failed.incrementAndGet();
                    }
                    int processed = counters.processed.incrementAndGet();
                    if (processed % commitEvery == 0) {
                        index.commitAndRefresh();
                        double seconds = Math.max(1, Duration.between(started, Instant.now()).toSeconds());
                        log.info("Indexed {}/{} books ({} books/s)", processed, files.size(),
                                String.format(Locale.ROOT, "%.1f", processed / seconds));
                    }
                });
            }
        } finally {
            workers.shutdown();
            while (!workers.awaitTermination(1, TimeUnit.MINUTES)) {
                log.debug("Waiting for indexing threads to finish");
            }
        }
    }

    private void indexBook(FileInfo file, Counters counters) {
        String status;
        String error = null;
        ExtractedBook book = null;
        try {
            book = extractor.extract(file.path);
            status = book.hasText() ? IndexFields.STATUS_OK : IndexFields.STATUS_NO_TEXT;
        } catch (Exception | StackOverflowError e) {
            status = IndexFields.STATUS_FAILED;
            error = truncate(e.toString());
            log.warn("Failed to extract {}: {}", file.path, error);
            synchronized (recentFailures) {
                if (recentFailures.size() >= MAX_RECENT_FAILURES) {
                    recentFailures.removeFirst();
                }
                recentFailures.add(new IndexStatus.Failure(file.path.toString(), error));
            }
        }

        try {
            List<Document> documents = new ArrayList<>();
            if (book != null) {
                String searchableTitle = joinNonNull(fileNameWithoutExtension(file.path), book.title());
                List<String> pages = book.pages();
                for (int i = 0; i < pages.size(); i++) {
                    String text = pages.get(i);
                    if (!text.isBlank()) {
                        documents.add(pageDocument(file.bookId, i + 1, text, searchableTitle, book.author()));
                    }
                }
            }
            // The book document goes last in the block, so it is only visible together with its pages.
            documents.add(bookDocument(file, book, status, error));

            index.writer().deleteDocuments(new Term(IndexFields.BOOK_ID, file.bookId));
            index.writer().addDocuments(documents);
        } catch (IOException | RuntimeException e) {
            log.error("Failed to write {} to the index", file.path, e);
            counters.failed.incrementAndGet();
            return;
        }

        switch (status) {
            case IndexFields.STATUS_OK -> counters.indexed.incrementAndGet();
            case IndexFields.STATUS_NO_TEXT -> counters.noText.incrementAndGet();
            default -> counters.failed.incrementAndGet();
        }
    }

    private static Document pageDocument(String bookId, int page, String text, String title, String author) {
        Document doc = new Document();
        doc.add(new StringField(IndexFields.TYPE, IndexFields.TYPE_PAGE, Field.Store.NO));
        doc.add(new StringField(IndexFields.BOOK_ID, bookId, Field.Store.YES));
        doc.add(new SortedDocValuesField(IndexFields.BOOK_ID, new BytesRef(bookId)));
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

    private static Document bookDocument(FileInfo file, ExtractedBook book, String status, String error) {
        Document doc = new Document();
        doc.add(new StringField(IndexFields.TYPE, IndexFields.TYPE_BOOK, Field.Store.NO));
        doc.add(new StringField(IndexFields.BOOK_ID, file.bookId, Field.Store.YES));
        // Lucene requires the same schema for a field in every document, pages have doc values on bookId.
        doc.add(new SortedDocValuesField(IndexFields.BOOK_ID, new BytesRef(file.bookId)));
        doc.add(new StoredField(IndexFields.PATH, file.path.toString()));
        doc.add(new StoredField(IndexFields.FILE_NAME, file.path.getFileName().toString()));
        doc.add(new TextField(IndexFields.TITLE, fileNameWithoutExtension(file.path), Field.Store.NO));
        doc.add(new StoredField(IndexFields.LAST_MODIFIED, file.lastModified));
        doc.add(new StoredField(IndexFields.FILE_SIZE, file.size));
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

    private Map<String, FileInfo> findPdfs(List<Path> missingRoots) throws IOException {
        Map<String, FileInfo> result = new HashMap<>();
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
                    if (cancelRequested.get()) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (attrs.isRegularFile() && file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".pdf")) {
                        String bookId = bookId(file);
                        result.put(bookId, new FileInfo(bookId, file, attrs.lastModifiedTime().toMillis(), attrs.size()));
                        int count = result.size();
                        if (count % 10_000 == 0) {
                            log.info("Found {} PDF files so far", count);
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

    private Map<String, IndexedBook> loadIndexedBooks() {
        return index.withSearcher(searcher -> {
            Map<String, IndexedBook> result = new HashMap<>();
            Term bookType = new Term(IndexFields.TYPE, IndexFields.TYPE_BOOK);
            Set<String> fields = Set.of(IndexFields.BOOK_ID, IndexFields.PATH, IndexFields.LAST_MODIFIED,
                    IndexFields.FILE_SIZE);
            for (LeafReaderContext leaf : searcher.getIndexReader().leaves()) {
                LeafReader reader = leaf.reader();
                PostingsEnum postings = reader.postings(bookType, PostingsEnum.NONE);
                if (postings == null) {
                    continue;
                }
                Bits liveDocs = reader.getLiveDocs();
                StoredFields storedFields = reader.storedFields();
                for (int doc = postings.nextDoc(); doc != DocIdSetIterator.NO_MORE_DOCS; doc = postings.nextDoc()) {
                    if (liveDocs != null && !liveDocs.get(doc)) {
                        continue;
                    }
                    Document document = storedFields.document(doc, fields);
                    result.put(document.get(IndexFields.BOOK_ID), new IndexedBook(
                            document.getField(IndexFields.LAST_MODIFIED).numericValue().longValue(),
                            document.getField(IndexFields.FILE_SIZE).numericValue().longValue(),
                            document.get(IndexFields.PATH)));
                }
            }
            return result;
        });
    }

    /**
     * Stable id of a book: derived from its absolute path, so the same file always maps to the same id.
     */
    static String bookId(Path file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(file.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 10);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String fileNameWithoutExtension(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String joinNonNull(String a, String b) {
        return b == null ? a : a + " " + b;
    }

    private static String truncate(String value) {
        return value.length() <= MAX_ERROR_LENGTH ? value : value.substring(0, MAX_ERROR_LENGTH) + "...";
    }

    @PreDestroy
    public void shutdown() throws InterruptedException {
        cancelRequested.set(true);
        coordinator.shutdown();
        if (!coordinator.awaitTermination(2, TimeUnit.MINUTES)) {
            log.warn("Library scan did not stop in time");
        }
    }

    private record FileInfo(String bookId, Path path, long lastModified, long size) {
    }

    private record IndexedBook(long lastModified, long size, String path) {
    }

    private static final class Counters {
        final AtomicInteger filesFound = new AtomicInteger();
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
