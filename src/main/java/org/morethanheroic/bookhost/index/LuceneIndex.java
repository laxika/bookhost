package org.morethanheroic.bookhost.index;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import jakarta.annotation.PreDestroy;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.index.ConcurrentMergeScheduler;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.store.AlreadyClosedException;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.morethanheroic.bookhost.config.BookhostProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Owns the on-disk Lucene index: a single {@link IndexWriter} (thread safe, shared by all indexing threads)
 * and a {@link SearcherManager} that hands out near-real-time searchers.
 * <p>
 * Lucene closes the writer for good after a tragic error (disk full, out of memory, an I/O error while
 * flushing or merging). {@link #reopenIfClosed()} replaces it with a new writer on the last commit, so the
 * application recovers once the cause is fixed, without a restart.
 */
@Component
public class LuceneIndex {

    private static final Logger log = LoggerFactory.getLogger(LuceneIndex.class);

    private final Analyzer analyzer = new BookAnalyzer();
    private final Directory directory;
    private final BookhostProperties properties;
    private volatile IndexWriter writer;
    private volatile SearcherManager searcherManager;

    public LuceneIndex(BookhostProperties properties) throws IOException {
        Path indexPath = properties.index().path().toAbsolutePath();
        Files.createDirectories(indexPath);
        log.info("Opening Lucene index at {}", indexPath);

        this.properties = properties;
        this.directory = FSDirectory.open(indexPath);
        this.writer = openWriter();
        this.searcherManager = new SearcherManager(writer, null);
    }

    private IndexWriter openWriter() throws IOException {
        // A config cannot be shared between writers, so every writer gets a new one.
        IndexWriterConfig config = new IndexWriterConfig(analyzer)
                .setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND)
                .setRAMBufferSizeMB(properties.index().ramBufferMb())
                .setMergeScheduler(new ConcurrentMergeScheduler());
        return new IndexWriter(directory, config);
    }

    public Analyzer analyzer() {
        return analyzer;
    }

    public IndexWriter writer() {
        return writer;
    }

    /**
     * Why the writer can no longer be used: the error that made Lucene close it, or null while it is open.
     */
    public Throwable writerFailure() {
        IndexWriter current = writer;
        if (current.isOpen()) {
            return null;
        }
        Throwable tragic = current.getTragicException();
        return tragic != null ? tragic : new AlreadyClosedException("the index writer is closed");
    }

    /**
     * Opens a new writer (and searcher manager) if the current writer was closed, e.g. after a tragic error.
     * Changes that were not committed before the error are lost; the index is back at its last commit.
     *
     * @return true if the writer was reopened
     */
    public synchronized boolean reopenIfClosed() throws IOException {
        if (writer.isOpen()) {
            return false;
        }
        log.warn("The index writer was closed ({}); reopening the index at its last commit",
                String.valueOf(writerFailure()));
        IndexWriter newWriter = openWriter();
        SearcherManager oldManager = searcherManager;
        searcherManager = new SearcherManager(newWriter, null);
        writer = newWriter;
        // Searchers already acquired from the old manager stay usable until they are released.
        oldManager.close();
        return true;
    }

    /**
     * Runs the callback with a searcher, releasing it afterward.
     */
    public <T> T withSearcher(SearcherCallback<T> callback) {
        try {
            SearcherManager manager = searcherManager;
            IndexSearcher searcher;
            try {
                searcher = manager.acquire();
            } catch (AlreadyClosedException e) {
                // The index was reopened between reading the field and acquiring: use the new manager.
                manager = searcherManager;
                searcher = manager.acquire();
            }
            try {
                return callback.apply(searcher);
            } finally {
                manager.release(searcher);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Commits pending changes to disk and makes them visible to new searches.
     */
    public synchronized void commitAndRefresh() {
        try {
            writer.commit();
            searcherManager.maybeRefresh();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @PreDestroy
    public void close() throws IOException {
        log.info("Closing Lucene index");
        try {
            searcherManager.close();
            if (writer.isOpen()) {
                writer.commit();
                writer.close();
            }
        } finally {
            directory.close();
        }
    }

    @FunctionalInterface
    public interface SearcherCallback<T> {
        T apply(IndexSearcher searcher) throws IOException;
    }
}
