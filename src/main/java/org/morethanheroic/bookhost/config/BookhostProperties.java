package org.morethanheroic.bookhost.config;

import java.nio.file.Path;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * All application settings, bound from the {@code bookhost.*} namespace.
 */
@ConfigurationProperties("bookhost")
public record BookhostProperties(
        Library library,
        Index index,
        Indexing indexing,
        ArchiveCache archiveCache
) {

    public BookhostProperties {
        if (library == null) {
            library = new Library(List.of());
        }
        if (index == null) {
            index = new Index(Path.of("data/index"), 256);
        }
        if (indexing == null) {
            indexing = new Indexing(0, true, 200);
        }
        if (archiveCache == null) {
            archiveCache = new ArchiveCache(Path.of("data/archive-cache"), 2048);
        }
    }

    /**
     * PDFs inside archives are extracted here when opened from the web page or an MCP link, and reused.
     *
     * @param path      cache folder
     * @param maxSizeMb the least recently opened PDFs are deleted when the cache grows beyond this
     */
    public record ArchiveCache(
            @DefaultValue("data/archive-cache") Path path,
            @DefaultValue("2048") long maxSizeMb
    ) {
    }

    /**
     * @param folders the folders that are scanned (recursively) for PDF files
     */
    public record Library(@DefaultValue List<Path> folders) {
    }

    /**
     * @param path        where the Lucene index is stored on disk
     * @param ramBufferMb RAM the index writer may use before flushing a segment
     */
    public record Index(
            @DefaultValue("data/index") Path path,
            @DefaultValue("256") int ramBufferMb
    ) {
    }

    /**
     * @param threads       number of PDFs extracted in parallel; 0 means "number of CPU cores"
     * @param scanOnStartup whether a library scan starts automatically when the application starts
     * @param commitEvery   commit the index (and make new books searchable) after this many processed books
     */
    public record Indexing(
            @DefaultValue("0") int threads,
            @DefaultValue("true") boolean scanOnStartup,
            @DefaultValue("200") int commitEvery
    ) {

        public int effectiveThreads() {
            return threads > 0 ? threads : Math.max(1, Runtime.getRuntime().availableProcessors());
        }
    }
}
