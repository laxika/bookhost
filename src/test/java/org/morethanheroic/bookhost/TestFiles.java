package org.morethanheroic.bookhost;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

/**
 * Builds test PDFs and archives.
 */
final class TestFiles {

    private TestFiles() {
    }

    /**
     * A PDF: a list of pages, each a list of paragraphs, each a list of lines. Paragraphs are separated by a
     * bigger vertical gap and an indented first line, like in a book.
     */
    static byte[] pdf(List<List<List<String>>> pages) throws IOException {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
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
            document.save(out);
            return out.toByteArray();
        }
    }

    /**
     * A one-page PDF with one paragraph per string.
     */
    static byte[] pdf(String... paragraphs) throws IOException {
        return pdf(List.of(java.util.Arrays.stream(paragraphs).map(List::of).toList()));
    }

    static void write(Path file, byte[] content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content);
    }

    static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /**
     * A RAR5 archive with uncompressed ("store") entries, written per the RAR 5.0 archive format specification.
     * Folder entries are added for every folder in the entry paths, like WinRAR does.
     */
    static byte[] rar5(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00});
        // Main archive header: type 1, no flags, archive flags 0.
        writeHeader(out, 1, 0, vint(0), null);

        TreeSet<String> folders = new TreeSet<>();
        for (String name : entries.keySet()) {
            for (int i = name.indexOf('/'); i > 0; i = name.indexOf('/', i + 1)) {
                folders.add(name.substring(0, i));
            }
        }
        Map<String, byte[]> all = new LinkedHashMap<>();
        folders.forEach(folder -> all.put(folder, null));
        all.putAll(entries);

        for (Map.Entry<String, byte[]> entry : all.entrySet()) {
            byte[] name = entry.getKey().getBytes(StandardCharsets.UTF_8);
            byte[] data = entry.getValue();
            boolean directory = data == null;
            ByteArrayOutputStream fields = new ByteArrayOutputStream();
            fields.write(vint(directory ? 0x0001 : 0x0004));       // file flags: directory / data CRC32 present
            fields.write(vint(directory ? 0 : data.length));       // unpacked size
            fields.write(vint(directory ? 0x10 : 0x20));           // Windows attributes: directory / archive
            if (!directory) {
                CRC32 crc = new CRC32();
                crc.update(data);
                fields.write(uint32(crc.getValue()));
            }
            fields.write(vint(0));                                 // compression: version 0, method 0 = store
            fields.write(vint(0));                                 // host OS: Windows
            fields.write(vint(name.length));
            fields.write(name);
            writeHeader(out, 2, directory ? 0 : 0x0002, fields.toByteArray(), data);
        }
        // End of archive header: type 5, no flags, end of archive flags 0.
        writeHeader(out, 5, 0, vint(0), null);
        return out.toByteArray();
    }

    private static void writeHeader(ByteArrayOutputStream out, int type, int flags, byte[] fields, byte[] data)
            throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(vint(type));
        body.write(vint(flags));
        if ((flags & 0x0002) != 0) {
            body.write(vint(data.length));                         // data area size
        }
        body.write(fields);
        byte[] size = vint(body.size());
        CRC32 crc = new CRC32();
        crc.update(size);
        crc.update(body.toByteArray());
        out.write(uint32(crc.getValue()));
        out.write(size);
        out.write(body.toByteArray());
        if (data != null) {
            out.write(data);
        }
    }

    private static byte[] vint(long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        do {
            int b = (int) (value & 0x7F);
            value >>>= 7;
            out.write(value != 0 ? b | 0x80 : b);
        } while (value != 0);
        return out.toByteArray();
    }

    private static byte[] uint32(long value) {
        return new byte[]{(byte) value, (byte) (value >>> 8), (byte) (value >>> 16), (byte) (value >>> 24)};
    }
}
