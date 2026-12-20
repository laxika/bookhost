package org.morethanheroic.bookhost.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import org.morethanheroic.bookhost.config.BookhostProperties;
import org.morethanheroic.bookhost.index.ArchiveReader;
import org.morethanheroic.bookhost.search.SearchModels.BookInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Finds the file to serve for a book: the PDF itself, or, for a PDF inside an archive, a copy extracted into
 * the archive cache. The cache keeps the most recently opened PDFs up to a size limit, so clicking through the
 * pages of a search result does not unpack the archive again every time.
 */
@Component
public class PdfFileResolver {

    private static final Logger log = LoggerFactory.getLogger(PdfFileResolver.class);

    private final ArchiveReader archiveReader;
    private final Path cacheDir;
    private final long maxCacheBytes;

    public PdfFileResolver(ArchiveReader archiveReader, BookhostProperties properties) {
        this.archiveReader = archiveReader;
        this.cacheDir = properties.archiveCache().path().toAbsolutePath();
        this.maxCacheBytes = properties.archiveCache().maxSizeMb() * 1024 * 1024;
    }

    /**
     * @return the PDF on disk, or null if it (or its archive) no longer exists
     */
    public Path resolve(BookInfo book) throws IOException {
        if (!book.inArchive()) {
            Path path = Path.of(book.path());
            return Files.isRegularFile(path) ? path : null;
        }
        Path archive = Path.of(book.archive());
        if (!Files.isRegularFile(archive)) {
            return null;
        }
        Files.createDirectories(cacheDir);
        Path cached = cacheDir.resolve(book.bookId() + ".pdf");
        synchronized (this) {
            if (Files.isRegularFile(cached)
                    && Files.getLastModifiedTime(cached).compareTo(Files.getLastModifiedTime(archive)) >= 0) {
                // Mark as recently used; extraction times are always newer than the archive's anyway.
                Files.setLastModifiedTime(cached, FileTime.fromMillis(System.currentTimeMillis()));
                return cached;
            }
        }
        Path partial = Files.createTempFile(cacheDir, book.bookId(), ".part");
        try {
            archiveReader.extract(archive, book.archiveEntry(), partial);
            Files.move(partial, cached, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(partial);
        }
        trimCache(cached);
        return cached;
    }

    private synchronized void trimCache(Path keep) {
        try (Stream<Path> files = Files.list(cacheDir)) {
            List<Path> pdfs = files.filter(f -> f.toString().endsWith(".pdf")).sorted(Comparator.comparing(f -> {
                try {
                    return Files.getLastModifiedTime(f);
                } catch (IOException e) {
                    return FileTime.fromMillis(0);
                }
            })).toList();
            long total = 0;
            for (Path pdf : pdfs) {
                total += Files.size(pdf);
            }
            for (Path pdf : pdfs) {
                if (total <= maxCacheBytes) {
                    break;
                }
                if (!pdf.equals(keep)) {
                    long size = Files.size(pdf);
                    Files.deleteIfExists(pdf);
                    total -= size;
                }
            }
        } catch (IOException e) {
            log.warn("Cannot trim the archive cache {}: {}", cacheDir, e.toString());
        }
    }
}
