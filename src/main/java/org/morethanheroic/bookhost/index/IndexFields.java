package org.morethanheroic.bookhost.index;

/**
 * Field names and constants of the Lucene index.
 * <p>
 * The index holds two kinds of documents, distinguished by {@link #TYPE}:
 * <ul>
 *     <li>{@code book} - one per PDF file, holds the metadata used for incremental re-indexing and for display.</li>
 *     <li>{@code page} - one per PDF page, holds the page text. Searches run against these, then get grouped by book.</li>
 * </ul>
 * Both kinds share the {@link #BOOK_ID} term, so deleting by book id removes a book and all of its pages.
 */
public final class IndexFields {

    public static final String TYPE = "type";
    public static final String TYPE_BOOK = "book";
    public static final String TYPE_PAGE = "page";
    /** One per archive file: records that it was processed, so unchanged archives are not reopened. */
    public static final String TYPE_ARCHIVE = "archive";

    public static final String BOOK_ID = "bookId";
    /** Display path; for a PDF in an archive: {@code D:\x.rar!/folder/book.pdf}. */
    public static final String PATH = "path";
    /** The file on disk a book comes from: the PDF itself, or the archive containing it. On all document types. */
    public static final String SOURCE_FILE = "sourceFile";
    /** For a PDF in an archive: the entry path, preceded by the paths of nested archives (multi-valued, in order). */
    public static final String ENTRY = "entry";
    /** On archive documents: how many PDFs the archive contained. */
    public static final String PDF_COUNT = "pdfCount";
    public static final String FILE_NAME = "fileName";
    public static final String TITLE = "title";
    public static final String AUTHOR = "author";
    public static final String LAST_MODIFIED = "lastModified";
    public static final String FILE_SIZE = "fileSize";
    public static final String PAGE_COUNT = "pageCount";
    public static final String STATUS = "status";
    public static final String ERROR = "error";

    public static final String PAGE = "page";
    public static final String CONTENT = "content";

    public static final String STATUS_OK = "ok";
    public static final String STATUS_NO_TEXT = "no_text";
    public static final String STATUS_FAILED = "failed";

    /**
     * Written between paragraphs of the extracted page text. Highlighting breaks passages on it,
     * which is how search results can return whole matching paragraphs.
     */
    public static final char PARAGRAPH_SEPARATOR = '\u2029';

    private IndexFields() {
    }
}
