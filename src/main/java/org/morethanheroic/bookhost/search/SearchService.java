package org.morethanheroic.bookhost.search;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.lucene.document.Document;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.queryparser.classic.ParseException;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.Sort;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.grouping.GroupDocs;
import org.apache.lucene.search.grouping.GroupingSearch;
import org.apache.lucene.search.grouping.TopGroups;
import org.apache.lucene.search.uhighlight.CustomSeparatorBreakIterator;
import org.apache.lucene.search.uhighlight.UnifiedHighlighter;
import org.apache.lucene.util.BytesRef;
import org.morethanheroic.bookhost.index.IndexFields;
import org.morethanheroic.bookhost.index.LuceneIndex;
import org.morethanheroic.bookhost.search.SearchModels.BookHit;
import org.morethanheroic.bookhost.search.SearchModels.BookInfo;
import org.morethanheroic.bookhost.search.SearchModels.BookListResponse;
import org.morethanheroic.bookhost.search.SearchModels.BookMatch;
import org.morethanheroic.bookhost.search.SearchModels.BookSearchResponse;
import org.morethanheroic.bookhost.search.SearchModels.PageHit;
import org.morethanheroic.bookhost.search.SearchModels.PageText;
import org.morethanheroic.bookhost.search.SearchModels.SearchResponse;
import org.morethanheroic.bookhost.search.SearchModels.Snippet;
import org.springframework.stereotype.Service;

/**
 * Runs queries against the page documents of the index, groups the matching pages by book and
 * highlights the matching paragraphs of each page.
 */
@Service
public class SearchService {

    private static final Query PAGE_FILTER = new TermQuery(new Term(IndexFields.TYPE, IndexFields.TYPE_PAGE));
    private static final Query BOOK_FILTER = new TermQuery(new Term(IndexFields.TYPE, IndexFields.TYPE_BOOK));
    private static final int MAX_HIGHLIGHT_CHARS = 200_000;

    private final LuceneIndex index;

    public SearchService(LuceneIndex index) {
        this.index = index;
    }

    /**
     * Full search: matching books, their best matching pages and the matching paragraphs on those pages.
     */
    public SearchResponse search(String queryText, int offset, int limit, int pagesPerBook,
                                 int snippetsPerPage, int maxSnippetChars) throws InvalidQueryException {
        long start = System.nanoTime();
        Query userQuery = parse(queryText);

        return index.withSearcher(searcher -> {
            TopGroups<BytesRef> groups = groupedSearch(searcher, userQuery, offset, limit, pagesPerBook);
            if (groups == null) {
                return new SearchResponse(queryText, 0, 0, offset, limit, elapsedMs(start), List.of());
            }

            List<Integer> docIds = new ArrayList<>();
            for (GroupDocs<BytesRef> group : groups.groups) {
                for (ScoreDoc scoreDoc : group.scoreDocs()) {
                    docIds.add(scoreDoc.doc);
                }
            }
            Map<Integer, List<Snippet>> snippets = highlight(searcher, userQuery, docIds, snippetsPerPage, maxSnippetChars);

            StoredFields storedFields = searcher.storedFields();
            List<BookHit> books = new ArrayList<>();
            for (GroupDocs<BytesRef> group : groups.groups) {
                String bookId = group.groupValue().utf8ToString();
                List<PageHit> pages = new ArrayList<>();
                for (ScoreDoc scoreDoc : group.scoreDocs()) {
                    Document page = storedFields.document(scoreDoc.doc, java.util.Set.of(IndexFields.PAGE));
                    pages.add(new PageHit(
                            page.getField(IndexFields.PAGE).numericValue().intValue(),
                            scoreDoc.score,
                            snippets.getOrDefault(scoreDoc.doc, List.of())));
                }
                float score = group.scoreDocs().length > 0 ? group.scoreDocs()[0].score : 0f;
                BookInfo info = loadBook(searcher, bookId).orElse(BookInfo.unknown(bookId));
                books.add(new BookHit(info, score, group.totalHits().value(), pages));
            }

            return new SearchResponse(queryText, totalGroups(groups), groups.totalHitCount, offset, limit,
                    elapsedMs(start), books);
        });
    }

    /**
     * Light-weight search: only the list of matching books and how many pages match in each, no text.
     * Suited to "which books mention X at all" questions over thousands of results.
     */
    public BookListResponse searchBooks(String queryText, int offset, int limit) throws InvalidQueryException {
        long start = System.nanoTime();
        Query userQuery = parse(queryText);

        return index.withSearcher(searcher -> {
            TopGroups<BytesRef> groups = groupedSearch(searcher, userQuery, offset, limit, 1);
            if (groups == null) {
                return new BookListResponse(queryText, 0, 0, offset, limit, elapsedMs(start), List.of());
            }
            List<BookMatch> books = new ArrayList<>();
            for (GroupDocs<BytesRef> group : groups.groups) {
                String bookId = group.groupValue().utf8ToString();
                BookInfo info = loadBook(searcher, bookId).orElse(BookInfo.unknown(bookId));
                books.add(new BookMatch(info.bookId(), info.fileName(), info.title(), info.author(),
                        group.totalHits().value()));
            }
            return new BookListResponse(queryText, totalGroups(groups), groups.totalHitCount, offset, limit,
                    elapsedMs(start), books);
        });
    }

    public Optional<BookInfo> book(String bookId) {
        return index.withSearcher(searcher -> loadBook(searcher, bookId));
    }

    /**
     * Every matching page of one book, in page order or by relevance, with the matching paragraphs.
     */
    public Optional<BookSearchResponse> searchInBook(String bookId, String queryText, boolean pageOrder, int offset,
                                                     int limit, int snippetsPerPage, int maxSnippetChars)
            throws InvalidQueryException {
        Query userQuery = parse(queryText);
        return index.withSearcher(searcher -> {
            Optional<BookInfo> book = loadBook(searcher, bookId);
            if (book.isEmpty()) {
                return Optional.empty();
            }
            Query query = new BooleanQuery.Builder()
                    .add(userQuery, BooleanClause.Occur.MUST)
                    .add(PAGE_FILTER, BooleanClause.Occur.FILTER)
                    .add(new TermQuery(new Term(IndexFields.BOOK_ID, bookId)), BooleanClause.Occur.FILTER)
                    .build();
            // A book has at most a few thousand pages, so collecting all hits and sorting in memory is cheap.
            TopDocs top = searcher.search(query, Math.max(1, book.get().pageCount()));
            StoredFields storedFields = searcher.storedFields();
            List<int[]> hits = new ArrayList<>(); // [docId, page]
            Map<Integer, Float> scores = new java.util.HashMap<>();
            for (ScoreDoc scoreDoc : top.scoreDocs) {
                int page = storedFields.document(scoreDoc.doc, java.util.Set.of(IndexFields.PAGE))
                        .getField(IndexFields.PAGE).numericValue().intValue();
                hits.add(new int[]{scoreDoc.doc, page});
                scores.put(scoreDoc.doc, scoreDoc.score);
            }
            if (pageOrder) {
                hits.sort(java.util.Comparator.comparingInt(hit -> hit[1]));
            }
            List<int[]> slice = hits.subList(Math.min(offset, hits.size()), Math.min(offset + limit, hits.size()));
            Map<Integer, List<Snippet>> snippets = highlight(searcher, userQuery,
                    slice.stream().map(hit -> hit[0]).toList(), snippetsPerPage, maxSnippetChars);
            List<PageHit> pages = slice.stream()
                    .map(hit -> new PageHit(hit[1], scores.get(hit[0]), snippets.getOrDefault(hit[0], List.of())))
                    .toList();
            return Optional.of(new BookSearchResponse(queryText, book.get(), hits.size(), offset, limit, pages));
        });
    }

    public Optional<PageText> page(String bookId, int pageNumber) {
        return index.withSearcher(searcher -> {
            Query query = new BooleanQuery.Builder()
                    .add(PAGE_FILTER, BooleanClause.Occur.FILTER)
                    .add(new TermQuery(new Term(IndexFields.BOOK_ID, bookId)), BooleanClause.Occur.FILTER)
                    .add(IntPoint.newExactQuery(IndexFields.PAGE, pageNumber), BooleanClause.Occur.FILTER)
                    .build();
            TopDocs top = searcher.search(query, 1);
            Optional<BookInfo> book = loadBook(searcher, bookId);
            if (book.isEmpty()) {
                return Optional.empty();
            }
            if (pageNumber < 1 || (book.get().pageCount() > 0 && pageNumber > book.get().pageCount())) {
                return Optional.empty();
            }
            // Pages without text (blank or scanned) have no page document; report them as empty.
            String text = top.scoreDocs.length == 0 ? ""
                    : searcher.storedFields().document(top.scoreDocs[0].doc).get(IndexFields.CONTENT);
            return Optional.of(new PageText(book.get(), pageNumber,
                    text.replace(String.valueOf(IndexFields.PARAGRAPH_SEPARATOR), "\n\n")));
        });
    }

    /**
     * Books, and archives, with the given status.
     */
    public List<BookInfo> booksWithStatus(String status, int limit) {
        return index.withSearcher(searcher -> {
            Query bookOrArchive = new BooleanQuery.Builder()
                    .add(BOOK_FILTER, BooleanClause.Occur.SHOULD)
                    .add(new TermQuery(new Term(IndexFields.TYPE, IndexFields.TYPE_ARCHIVE)), BooleanClause.Occur.SHOULD)
                    .build();
            Query query = new BooleanQuery.Builder()
                    .add(bookOrArchive, BooleanClause.Occur.FILTER)
                    .add(new TermQuery(new Term(IndexFields.STATUS, status)), BooleanClause.Occur.FILTER)
                    .build();
            TopDocs top = searcher.search(query, limit);
            List<BookInfo> result = new ArrayList<>();
            StoredFields storedFields = searcher.storedFields();
            for (ScoreDoc scoreDoc : top.scoreDocs) {
                result.add(toBookInfo(storedFields.document(scoreDoc.doc)));
            }
            return result;
        });
    }

    private Query parse(String queryText) throws InvalidQueryException {
        if (queryText == null || queryText.isBlank()) {
            throw new InvalidQueryException("The query must not be empty");
        }
        QueryParser parser = new QueryParser(IndexFields.CONTENT, index.analyzer());
        parser.setDefaultOperator(QueryParser.Operator.AND);
        parser.setAllowLeadingWildcard(false);
        try {
            return parser.parse(queryText);
        } catch (ParseException | IllegalArgumentException e) {
            throw new InvalidQueryException("Invalid query: " + e.getMessage());
        }
    }

    private static TopGroups<BytesRef> groupedSearch(IndexSearcher searcher, Query userQuery, int offset,
                                                     int limit, int pagesPerBook) throws IOException {
        Query query = new BooleanQuery.Builder()
                .add(userQuery, BooleanClause.Occur.MUST)
                .add(PAGE_FILTER, BooleanClause.Occur.FILTER)
                .build();

        GroupingSearch grouping = new GroupingSearch(IndexFields.BOOK_ID);
        grouping.setGroupSort(Sort.RELEVANCE);
        grouping.setSortWithinGroup(Sort.RELEVANCE);
        grouping.setGroupDocsLimit(pagesPerBook);
        grouping.setAllGroups(true);
        return grouping.search(searcher, query, offset, limit);
    }

    private static long totalGroups(TopGroups<BytesRef> groups) {
        return groups.totalGroupCount != null ? groups.totalGroupCount : groups.groups.length;
    }

    private Map<Integer, List<Snippet>> highlight(IndexSearcher searcher, Query query, List<Integer> docIds,
                                                  int snippetsPerPage, int maxSnippetChars) throws IOException {
        if (docIds.isEmpty() || snippetsPerPage <= 0) {
            return Map.of();
        }
        ObjectHighlighter highlighter = new ObjectHighlighter(UnifiedHighlighter.builder(searcher, index.analyzer())
                .withBreakIterator(() -> new CustomSeparatorBreakIterator(IndexFields.PARAGRAPH_SEPARATOR))
                .withFormatter(new ParagraphPassageFormatter(maxSnippetChars))
                .withMaxLength(MAX_HIGHLIGHT_CHARS)
                .withMaxNoHighlightPassages(0));

        int[] ids = docIds.stream().mapToInt(Integer::intValue).toArray();
        int[] maxPassages = new int[]{snippetsPerPage};
        Map<String, Object[]> highlights = highlighter.highlightAsObjects(
                new String[]{IndexFields.CONTENT}, query, ids, maxPassages);
        Object[] perDoc = highlights.get(IndexFields.CONTENT);

        Map<Integer, List<Snippet>> result = new java.util.HashMap<>();
        for (int i = 0; i < ids.length; i++) {
            if (perDoc != null && perDoc[i] instanceof List<?> list) {
                @SuppressWarnings("unchecked")
                List<Snippet> snippets = (List<Snippet>) list;
                result.put(ids[i], snippets);
            }
        }
        return result;
    }

    private static Optional<BookInfo> loadBook(IndexSearcher searcher, String bookId) throws IOException {
        Query query = new BooleanQuery.Builder()
                .add(BOOK_FILTER, BooleanClause.Occur.FILTER)
                .add(new TermQuery(new Term(IndexFields.BOOK_ID, bookId)), BooleanClause.Occur.FILTER)
                .build();
        TopDocs top = searcher.search(query, 1);
        if (top.scoreDocs.length == 0) {
            return Optional.empty();
        }
        return Optional.of(toBookInfo(searcher.storedFields().document(top.scoreDocs[0].doc)));
    }

    private static BookInfo toBookInfo(Document doc) {
        List<String> entries = List.of(doc.getValues(IndexFields.ENTRY));
        return new BookInfo(
                doc.get(IndexFields.BOOK_ID),
                doc.get(IndexFields.FILE_NAME),
                doc.get(IndexFields.TITLE),
                doc.get(IndexFields.AUTHOR),
                doc.get(IndexFields.PATH),
                entries.isEmpty() ? null : doc.get(IndexFields.SOURCE_FILE),
                entries,
                doc.getField(IndexFields.PAGE_COUNT) == null ? 0
                        : doc.getField(IndexFields.PAGE_COUNT).numericValue().intValue(),
                doc.get(IndexFields.STATUS),
                doc.get(IndexFields.ERROR));
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /**
     * Exposes the formatter's objects (our {@link Snippet} lists) instead of strings.
     */
    private static final class ObjectHighlighter extends UnifiedHighlighter {

        private ObjectHighlighter(Builder builder) {
            super(builder);
        }

        Map<String, Object[]> highlightAsObjects(String[] fields, Query query, int[] docIds, int[] maxPassages)
                throws IOException {
            return highlightFieldsAsObjects(fields, query, docIds, maxPassages);
        }
    }
}
