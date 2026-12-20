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
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.morethanheroic.bookhost.config.BookhostProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Owns the on-disk Lucene index: a single {@link IndexWriter} (thread safe, shared by all indexing threads)
 * and a {@link SearcherManager} that hands out near-real-time searchers.
 */
@Component
public class LuceneIndex {

    private static final Logger log = LoggerFactory.getLogger(LuceneIndex.class);

    private final Analyzer analyzer = new BookAnalyzer();
    private final Directory directory;
    private final IndexWriter writer;
    private final SearcherManager searcherManager;

    public LuceneIndex(BookhostProperties properties) throws IOException {
        Path indexPath = properties.index().path().toAbsolutePath();
        Files.createDirectories(indexPath);
        log.info("Opening Lucene index at {}", indexPath);

        IndexWriterConfig config = new IndexWriterConfig(analyzer)
                .setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND)
                .setRAMBufferSizeMB(properties.index().ramBufferMb())
                .setMergeScheduler(new ConcurrentMergeScheduler());

        this.directory = FSDirectory.open(indexPath);
        this.writer = new IndexWriter(directory, config);
        this.searcherManager = new SearcherManager(writer, null);
    }

    public Analyzer analyzer() {
        return analyzer;
    }

    public IndexWriter writer() {
        return writer;
    }

    /**
     * Runs the callback with a searcher, releasing it afterward.
     */
    public <T> T withSearcher(SearcherCallback<T> callback) {
        try {
            IndexSearcher searcher = searcherManager.acquire();
            try {
                return callback.apply(searcher);
            } finally {
                searcherManager.release(searcher);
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
