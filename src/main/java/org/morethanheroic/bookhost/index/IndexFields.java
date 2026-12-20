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

    public static final String BOOK_ID = "bookId";
    public static final String PATH = "path";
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
