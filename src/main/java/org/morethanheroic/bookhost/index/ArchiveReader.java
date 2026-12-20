package org.morethanheroic.bookhost.index;

import java.io.Closeable;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.sf.sevenzipjbinding.ExtractAskMode;
import net.sf.sevenzipjbinding.ExtractOperationResult;
import net.sf.sevenzipjbinding.IArchiveExtractCallback;
import net.sf.sevenzipjbinding.IArchiveOpenCallback;
import net.sf.sevenzipjbinding.IArchiveOpenVolumeCallback;
import net.sf.sevenzipjbinding.IInArchive;
import net.sf.sevenzipjbinding.IInStream;
import net.sf.sevenzipjbinding.ISequentialOutStream;
import net.sf.sevenzipjbinding.PropID;
import net.sf.sevenzipjbinding.SevenZip;
import net.sf.sevenzipjbinding.SevenZipException;
import net.sf.sevenzipjbinding.SevenZipNativeInitializationException;
import net.sf.sevenzipjbinding.impl.RandomAccessFileInStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Reads PDFs out of archives (RAR4, RAR5, multi-volume RAR, ZIP, 7z) using the 7-Zip engine.
 * <p>
 * Every folder inside an archive is covered (archives list their entries with full paths), and archives inside
 * archives are opened too, up to {@link #MAX_NESTING} levels deep. An entry is identified by its chain of entry
 * paths: {@code ["docs/inner.rar", "books/caesar.pdf"]} is {@code books/caesar.pdf} inside {@code docs/inner.rar}
 * inside the archive file.
 */
@Component
public class ArchiveReader {

    private static final Logger log = LoggerFactory.getLogger(ArchiveReader.class);

    /** How many archives deep we look: an archive in an archive in an archive. */
    public static final int MAX_NESTING = 3;

    private static final Pattern SECONDARY_VOLUME = Pattern.compile("(?i).*\\.part0*(\\d+)\\.rar$");

    private static volatile boolean initialized;

    /**
     * Whether the file name is an archive this reader opens. Secondary volumes of a multi-volume RAR
     * ({@code .part2.rar}, ...) are not: they are read through the first volume.
     */
    public static boolean isArchive(String fileName) {
        String name = fileName.toLowerCase(Locale.ROOT);
        if (name.endsWith(".zip") || name.endsWith(".7z")) {
            return true;
        }
        if (!name.endsWith(".rar")) {
            return false;
        }
        Matcher volume = SECONDARY_VOLUME.matcher(name);
        return !volume.matches() || Integer.parseInt(volume.group(1)) == 1;
    }

    public static boolean isPdf(String fileName) {
        return fileName.toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    /**
     * Extracts every PDF in the archive (in all its folders and in nested archives) one by one to a temporary
     * file and hands it to the visitor. The file is deleted when the visitor returns, unless the visitor takes
     * ownership of it ({@link PdfVisitor#visit} returning true).
     */
    public void forEachPdf(Path archive, PdfVisitor visitor) throws IOException {
        ensureInitialized();
        visitArchive(archive, List.of(), visitor, 1);
    }

    /**
     * Extracts one PDF, addressed by its entry chain, to the given target file.
     */
    public void extract(Path archive, List<String> entryChain, Path target) throws IOException {
        ensureInitialized();
        Path current = archive;
        List<Path> temporary = new ArrayList<>();
        try {
            for (int level = 0; level < entryChain.size(); level++) {
                boolean last = level == entryChain.size() - 1;
                Path out = last ? target : Files.createTempFile("bookhost-", ".archive");
                if (!last) {
                    temporary.add(out);
                }
                extractSingle(current, entryChain.get(level), out);
                current = out;
            }
        } finally {
            for (Path file : temporary) {
                Files.deleteIfExists(file);
            }
        }
    }

    private void visitArchive(Path archive, List<String> parentChain, PdfVisitor visitor, int depth)
            throws IOException {
        List<Pending> nestedArchives = new ArrayList<>();
        try (OpenArchive open = OpenArchive.open(archive)) {
            IInArchive in = open.archive;
            List<Integer> indices = new ArrayList<>();
            Map<Integer, String> paths = new HashMap<>();
            for (int i = 0; i < in.getNumberOfItems(); i++) {
                if (Boolean.TRUE.equals(in.getProperty(i, PropID.IS_FOLDER))) {
                    continue;
                }
                String path = normalize(in.getStringProperty(i, PropID.PATH));
                String name = path.substring(path.lastIndexOf('/') + 1);
                if (isPdf(name) || (depth < MAX_NESTING && isArchive(name))) {
                    indices.add(i);
                    paths.put(i, path);
                }
            }
            if (indices.isEmpty()) {
                return;
            }

            // One extraction pass over all wanted entries: solid archives are decompressed only once.
            ExtractToFiles callback = new ExtractToFiles(paths) {
                @Override
                void completed(String path, Path file, ExtractOperationResult result) throws IOException {
                    List<String> chain = append(parentChain, path);
                    if (result != ExtractOperationResult.OK) {
                        Files.deleteIfExists(file);
                        visitor.failed(chain, "Cannot extract from archive: " + result);
                    } else if (isPdf(path)) {
                        boolean kept = visitor.visit(chain, file);
                        if (!kept) {
                            Files.deleteIfExists(file);
                        }
                    } else {
                        nestedArchives.add(new Pending(chain, file));
                    }
                }
            };
            try {
                in.extract(indices.stream().mapToInt(Integer::intValue).toArray(), false, callback);
            } finally {
                callback.closeCurrent();
            }
        }

        for (Pending nested : nestedArchives) {
            try {
                visitArchive(nested.file, nested.chain, visitor, depth + 1);
            } catch (IOException | RuntimeException e) {
                visitor.failed(nested.chain, "Cannot open nested archive: " + e);
            } finally {
                Files.deleteIfExists(nested.file);
            }
        }
    }

    private static void extractSingle(Path archive, String entryPath, Path target) throws IOException {
        try (OpenArchive open = OpenArchive.open(archive)) {
            IInArchive in = open.archive;
            for (int i = 0; i < in.getNumberOfItems(); i++) {
                if (entryPath.equals(normalize(in.getStringProperty(i, PropID.PATH)))) {
                    ExtractOperationResult[] outcome = new ExtractOperationResult[1];
                    ExtractToFiles callback = new ExtractToFiles(Map.of(i, entryPath), target) {
                        @Override
                        void completed(String path, Path file, ExtractOperationResult result) {
                            outcome[0] = result;
                        }
                    };
                    try {
                        in.extract(new int[]{i}, false, callback);
                    } finally {
                        callback.closeCurrent();
                    }
                    if (outcome[0] != ExtractOperationResult.OK) {
                        throw new IOException("Cannot extract " + entryPath + " from " + archive + ": " + outcome[0]);
                    }
                    return;
                }
            }
        }
        throw new IOException("No entry " + entryPath + " in " + archive);
    }

    private static String normalize(String entryPath) {
        String path = entryPath == null ? "" : entryPath.replace('\\', '/');
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        return path;
    }

    private static List<String> append(List<String> chain, String entry) {
        List<String> result = new ArrayList<>(chain);
        result.add(entry);
        return List.copyOf(result);
    }

    private static void ensureInitialized() throws IOException {
        if (initialized) {
            return;
        }
        synchronized (ArchiveReader.class) {
            if (!initialized) {
                try {
                    SevenZip.initSevenZipFromPlatformJAR();
                    initialized = true;
                    log.info("7-Zip engine {} loaded", SevenZip.getSevenZipVersion().version);
                } catch (SevenZipNativeInitializationException e) {
                    throw new IOException("Cannot load the 7-Zip native library", e);
                }
            }
        }
    }

    /**
     * Receives the PDFs found in an archive.
     */
    public interface PdfVisitor {

        /**
         * @param entryChain the entry path in the archive, preceded by the paths of the nested archives
         * @param pdf        temporary file holding the extracted PDF
         * @return true if the visitor took ownership of the file and deletes it itself
         */
        boolean visit(List<String> entryChain, Path pdf) throws IOException;

        void failed(List<String> entryChain, String error);
    }

    private record Pending(List<String> chain, Path file) {
    }

    /**
     * Writes each extracted entry to its own temporary file (or to a fixed target) and reports completion.
     */
    private abstract static class ExtractToFiles implements IArchiveExtractCallback {

        private final Map<Integer, String> paths;
        private final Path fixedTarget;
        private String currentPath;
        private Path currentFile;
        private OutputStream currentStream;

        ExtractToFiles(Map<Integer, String> paths) {
            this(paths, null);
        }

        ExtractToFiles(Map<Integer, String> paths, Path fixedTarget) {
            this.paths = paths;
            this.fixedTarget = fixedTarget;
        }

        abstract void completed(String path, Path file, ExtractOperationResult result) throws IOException;

        @Override
        public ISequentialOutStream getStream(int index, ExtractAskMode mode) throws SevenZipException {
            if (mode != ExtractAskMode.EXTRACT || !paths.containsKey(index)) {
                return null;
            }
            try {
                currentPath = paths.get(index);
                String suffix = isPdf(currentPath) ? ".pdf" : ".archive";
                currentFile = fixedTarget != null ? fixedTarget : Files.createTempFile("bookhost-", suffix);
                currentStream = Files.newOutputStream(currentFile);
            } catch (IOException e) {
                throw new SevenZipException("Cannot create a temporary file", e);
            }
            return data -> {
                try {
                    currentStream.write(data);
                    return data.length;
                } catch (IOException e) {
                    throw new SevenZipException("Cannot write a temporary file", e);
                }
            };
        }

        @Override
        public void prepareOperation(ExtractAskMode mode) {
        }

        @Override
        public void setOperationResult(ExtractOperationResult result) throws SevenZipException {
            if (currentPath == null) {
                return;
            }
            String path = currentPath;
            Path file = currentFile;
            try {
                closeCurrent();
                completed(path, file, result);
            } catch (IOException e) {
                throw new SevenZipException("Cannot process " + path, e);
            }
        }

        void closeCurrent() throws IOException {
            if (currentStream != null) {
                currentStream.close();
            }
            currentStream = null;
            currentPath = null;
            currentFile = null;
        }

        @Override
        public void setTotal(long total) {
        }

        @Override
        public void setCompleted(long complete) {
        }
    }

    /**
     * An opened archive with its volume files; opens further volumes of multi-volume RARs on request.
     */
    private static final class OpenArchive implements IArchiveOpenVolumeCallback, IArchiveOpenCallback, Closeable {

        private final Map<String, RandomAccessFile> files = new HashMap<>();
        private String currentName;
        private IInArchive archive;

        static OpenArchive open(Path file) throws IOException {
            OpenArchive open = new OpenArchive();
            try {
                IInStream stream = open.getStream(file.toAbsolutePath().toString());
                if (stream == null) {
                    throw new FileNotFoundException(file.toString());
                }
                open.archive = SevenZip.openInArchive(null, stream, open);
                return open;
            } catch (IOException | RuntimeException e) {
                open.close();
                throw e;
            }
        }

        @Override
        public Object getProperty(PropID propID) {
            return propID == PropID.NAME ? currentName : null;
        }

        @Override
        public IInStream getStream(String fileName) throws SevenZipException {
            try {
                RandomAccessFile file = files.get(fileName);
                if (file == null) {
                    file = new RandomAccessFile(fileName, "r");
                    files.put(fileName, file);
                } else {
                    file.seek(0);
                }
                currentName = fileName;
                return new RandomAccessFileInStream(file);
            } catch (FileNotFoundException e) {
                return null; // a missing volume: 7-Zip reports the archive as incomplete
            } catch (IOException e) {
                throw new SevenZipException("Cannot open " + fileName, e);
            }
        }

        @Override
        public void setTotal(Long files, Long bytes) {
        }

        @Override
        public void setCompleted(Long files, Long bytes) {
        }

        @Override
        public void close() throws IOException {
            try {
                if (archive != null) {
                    archive.close();
                }
            } finally {
                for (RandomAccessFile file : files.values()) {
                    file.close();
                }
            }
        }
    }
}
