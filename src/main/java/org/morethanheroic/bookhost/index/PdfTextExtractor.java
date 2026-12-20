package org.morethanheroic.bookhost.index;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

/**
 * Extracts the text of a PDF page by page using PDFBox, in a single pass over the document.
 * Paragraph boundaries detected by PDFBox are kept as {@link IndexFields#PARAGRAPH_SEPARATOR};
 * line breaks inside a paragraph are joined and end-of-line hyphenation is undone.
 */
@Component
public class PdfTextExtractor {

    private static final Pattern HYPHENATED_LINE_BREAK = Pattern.compile("(\\p{L})[-\u00AD]\\n(\\p{Ll})");
    private static final Pattern LINE_BREAK = Pattern.compile("[ \\t\\x0B\\f]*\\n[ \\t\\x0B\\f]*");
    private static final Pattern PARAGRAPH_BREAKS = Pattern.compile("[ \\t\\n\\x0B\\f\u2029]*\u2029[ \\t\\n\\x0B\\f\u2029]*");
    private static final Pattern MULTI_SPACE = Pattern.compile("[ \\t\\x0B\\f\u00A0]{2,}");

    public ExtractedBook extract(Path file) throws IOException {
        // Temp-file backed stream cache keeps memory flat when parsing huge PDFs on many threads.
        try (PDDocument document = Loader.loadPDF(file.toFile(), "", null, null,
                IOUtils.createTempFileOnlyStreamCache())) {
            PDDocumentInformation info = document.getDocumentInformation();
            String title = info == null ? null : clean(info.getTitle());
            String author = info == null ? null : clean(info.getAuthor());

            int pageCount = document.getNumberOfPages();
            PagedTextStripper stripper = new PagedTextStripper(pageCount);
            stripper.writeText(document, stripper.buffer);

            return new ExtractedBook(title, author, pageCount, Arrays.asList(stripper.pages));
        }
    }

    static String normalize(String raw) {
        String text = raw.replace("\r\n", "\n").replace('\r', '\n');
        text = HYPHENATED_LINE_BREAK.matcher(text).replaceAll("$1$2");
        text = text.replace("\u00AD", "");
        text = LINE_BREAK.matcher(text).replaceAll(" ");
        text = PARAGRAPH_BREAKS.matcher(text).replaceAll(String.valueOf(IndexFields.PARAGRAPH_SEPARATOR));
        text = MULTI_SPACE.matcher(text).replaceAll(" ");
        text = text.replace("\u0000", "");
        return stripSeparators(text);
    }

    private static String stripSeparators(String text) {
        int start = 0;
        int end = text.length();
        while (start < end && isTrimmable(text.charAt(start))) {
            start++;
        }
        while (end > start && isTrimmable(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    private static boolean isTrimmable(char c) {
        return Character.isWhitespace(c) || c == IndexFields.PARAGRAPH_SEPARATOR || c == '\u00A0';
    }

    private static String clean(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.replace("\u0000", "").strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public record ExtractedBook(String title, String author, int pageCount, List<String> pages) {

        public boolean hasText() {
            return pages.stream().anyMatch(page -> !page.isBlank());
        }
    }

    /**
     * Collects the output of each page into its own string as PDFBox finishes it.
     */
    private static final class PagedTextStripper extends PDFTextStripper {

        private final StringWriter buffer = new StringWriter();
        private final String[] pages;

        private PagedTextStripper(int pageCount) {
            this.pages = new String[pageCount];
            Arrays.fill(pages, "");
            setSortByPosition(false);
            setLineSeparator("\n");
            setWordSeparator(" ");
            setParagraphStart("");
            setParagraphEnd(String.valueOf(IndexFields.PARAGRAPH_SEPARATOR));
            setPageStart("");
            setPageEnd("");
        }

        @Override
        protected void startPage(PDPage page) throws IOException {
            buffer.getBuffer().setLength(0);
            super.startPage(page);
        }

        @Override
        protected void endPage(PDPage page) throws IOException {
            super.endPage(page);
            int index = getCurrentPageNo() - 1;
            if (index >= 0 && index < pages.length) {
                pages[index] = normalize(buffer.toString());
            }
            buffer.getBuffer().setLength(0);
        }
    }
}
