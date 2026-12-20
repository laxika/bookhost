# Bookhost

Full-text search over a personal PDF library. Point it at one or more folders, and it indexes every page of
every PDF with Apache Lucene. That includes PDFs in all subfolders, at any depth, and PDFs inside RAR, ZIP and 7z
archives (also in folders inside archives and in archives inside archives). You can then search the whole library from a web page or a JSON API. Results show
**which books** contain the text, **which pages**, and **the matching paragraphs**.

## Why this project exists

I want to do research projects that need to search through thousands of books quickly and effectively.
Examples: "every book in my library that mentions Julius Caesar crossing the Rubicon, and what each one says
about it". The library is large: on the order of **100,000 PDF books**.

The end goal is an **MCP server** on top of this application, so AI models (Claude and others) can use the
library as a research tool. A model asks a question, searches the books, reads the matching paragraphs and pages,
narrows the search, and cites book and page. That is why the API is designed the way it is:

- Results are grouped by book, with page numbers and paragraph-level snippets, so a model can cite precisely.
- There is a compact "which books match" endpoint for broad questions over thousands of hits.
- A model can fetch the full text of any page to read the context around a hit.
- Responses are plain JSON, and snippets carry `**markdown-style**` highlights that a model can read directly.

The MCP server is built in: it runs inside the same Spring Boot server as the web page and the REST API, at
`/mcp`. See [MCP server](#mcp-server).

## Running it

Requirements: Java 25. The Gradle wrapper is included.

```powershell
.\gradlew.bat bootJar
java -jar build\libs\bookhost-1.0-SNAPSHOT.jar --bookhost.library.folders=D:/Books,E:/Papers
```

Then open http://localhost:8080 to search by hand, and connect your AI client to http://localhost:8080/mcp
(see below). The first scan starts automatically. Books become searchable in batches while
indexing runs, and the status line at the top of the page shows progress.

During development you can run `.\gradlew.bat bootRun --args="--bookhost.library.folders=D:/Books"` instead.

### Configuration

All settings live in `src/main/resources/application.yml`. You can override them on the command line, with
environment variables (`BOOKHOST_LIBRARY_FOLDERS=...`) or with an `application.yml` next to the jar.

| Setting | Default | Meaning |
|---|---|---|
| `bookhost.library.folders` | (none) | Folders scanned for PDFs and archives, including all subfolders at any depth. Comma separated, or a YAML list. |
| `bookhost.index.path` | `data/index` | Where the Lucene index is stored. |
| `bookhost.index.ram-buffer-mb` | `256` | Index writer RAM buffer. |
| `bookhost.indexing.threads` | `0` (= CPU cores) | PDFs parsed in parallel. |
| `bookhost.indexing.scan-on-startup` | `true` | Scan the library when the app starts. |
| `bookhost.indexing.commit-every` | `200` | Commit to disk and make new books searchable after this many books. |
| `bookhost.indexing.rescan-cron` | `-` (off) | Periodic rescan, e.g. `0 0 3 * * *` for every night at 3:00. |
| `bookhost.archive-cache.path` | `data/archive-cache` | PDFs from archives are extracted here when opened, and reused. |
| `bookhost.archive-cache.max-size-mb` | `2048` | The least recently opened PDFs are deleted beyond this size. |
| `bookhost.public-url` | `http://localhost:${server.port}` | Base of the PDF links given to MCP clients. Change it if you use another host name. |
| `server.port` | `8080` | HTTP port. |

For 100k books, give the JVM enough heap (for example `-Xmx4g`) and put the index on an SSD.

## Web page

http://localhost:8080 is a single search page:
- Type a query and press Enter. Results list the matching books, each with its best pages and the matching
  paragraphs highlighted.
- **Open PDF** opens the book in the browser's PDF viewer. Clicking a **page number** opens it at that page.
- **Show whole page** expands the full text of a page in place.
- The URL holds the query (`/?q=...`), so you can bookmark or share a search.

The PDFs are served by the app itself (`/api/books/{bookId}/file`). It only serves files that are in the index.

## MCP server

Endpoint: `http://localhost:8080/mcp`. It uses the streamable HTTP transport in stateless mode, so there are no
sessions and clients keep working when you restart the server. It is built with Spring AI's MCP server starter.
The tools live in `mcp/LibraryMcpTools.java`, and the server instructions sent to the model are in
`application.yml` (`spring.ai.mcp.server.instructions`).

| Tool | What it does |
|---|---|
| `search_library` | Full-text search over all books: the matching books, their best pages and the matching paragraphs with `**highlighted**` terms. |
| `list_matching_books` | Every book matching a query, with matching page counts and no text. Up to 2000 per call, cheap. Good for surveying a topic. |
| `search_in_book` | Every matching page of one book, in page order by default, with paragraphs. Good for following a topic through a book. |
| `read_pages` | Full text of up to 10 consecutive pages, for reading context before quoting. |
| `get_book` | Metadata of a book and a link to its PDF. |
| `library_status` | Number of books and pages indexed, and whether indexing is still running. |

Every hit carries `bookId`, `page` and a `pdfUrl` (`.../file#page=N`), so a model can cite precisely and give
you clickable links. List results include `nextOffset` when more results exist. Invalid queries come back as
tool errors that explain the syntax problem, so the model can fix its query and retry.

### Connecting clients

**Claude Code:**

```
claude mcp add --transport http bookhost http://localhost:8080/mcp
```

**Claude Desktop** (and other clients that only launch local stdio servers). Add this to
`claude_desktop_config.json`, using the `mcp-remote` bridge (requires Node.js):

```json
{
  "mcpServers": {
    "bookhost": { "command": "npx", "args": ["-y", "mcp-remote", "http://localhost:8080/mcp"] }
  }
}
```

**Any other MCP client** that supports streamable HTTP: point it at `http://localhost:8080/mcp`.

To test the endpoint by hand, use the MCP Inspector: `npx @modelcontextprotocol/inspector`, transport
"Streamable HTTP", URL `http://localhost:8080/mcp`.

## How indexing works

- **One Lucene document per PDF page**, plus one metadata document per book. A search matches pages, and the
  pages are then grouped by book (Lucene grouping), so you get "N books, M pages" with the best pages per book.
- **Text extraction** uses Apache PDFBox. PDFBox detects paragraph boundaries, and those boundaries are kept in the
  stored text (as U+2029). The highlighter splits passages on them, which is how results return real paragraphs
  instead of arbitrary fragments. Line breaks inside a paragraph are joined, and end-of-line hyphenation
  ("Cae-/sar") is undone.
- **Analysis** is language-neutral: Unicode word splitting, lower-casing and accent folding (`kiraly` matches
  `király`, `cesar` matches `César`). There is no stemming and there are no stop words, so exact words and
  phrases like `"to be or not to be"` work.
- **Deep scanning.** Every library folder is walked recursively: all subfolders, at any depth.
- **Archives.** `.rar` (RAR4 and RAR5), `.zip` and `.7z` files are opened with the 7-Zip engine
  (`sevenzipjbinding`, which bundles native libraries for Windows, Linux and macOS):
  - Every PDF in the archive is indexed, whichever folder inside the archive it is in.
  - Archives inside archives are opened too, up to 3 levels deep (`a.rar` → `inner.zip` → `deep.7z`).
  - Multi-volume RARs are read through their first volume. Files named `.part2.rar`, `.part3.rar`, ... and
    `.r00`, `.r01`, ... are not opened separately.
  - Each archive is unpacked in one pass, which keeps solid RARs fast. Its PDFs are extracted one at a time to
    temporary files, indexed in parallel and deleted again. The archive itself is never modified.
  - A book from an archive has a path like `D:\Books\Classics.rar!/Rome/Livy.pdf`. Its `archive` and
    `archiveEntry` fields tell where it is. `title:` queries also match the archive's name.
  - When such a PDF is opened from the web page or an MCP link, it is extracted into the archive cache.
  - Password-protected and corrupt archives are recorded as failed. A PDF in an archive that cannot be extracted
    is recorded as a failed book.
- **Scans are incremental.** Change detection works per file on disk, a PDF or an archive, by path, size and
  modification time:
  - New and changed files are (re)indexed. When an archive changes, all of its books are reindexed.
  - Books whose file (or archive) was deleted are removed from the index.
  - Unchanged files are skipped. An unchanged archive is not even opened.
  - Files that fail to parse are recorded and not retried until they change.
  - If a configured folder is missing (for example an unplugged drive), its books are **kept** in the index.
- A book's id is derived from its path (for books in archives, the archive path plus the entry path). Moving a
  file means it gets reindexed under a new id.
- Scanned PDFs without a text layer are indexed with status `no_text` and cannot be searched (no OCR yet).

## Query syntax

Bookhost uses the Lucene classic query syntax. **All terms must match by default** (AND).

| Query | Finds |
|---|---|
| `caesar rubicon` | pages containing both words |
| `"julius caesar"` | the exact phrase |
| `"caesar rubicon"~10` | both words within 10 positions of each other |
| `caesar OR pompey` | either word |
| `caesar -pompey` / `caesar AND NOT pompey` | caesar, without pompey on the same page |
| `legion*` | legion, legions, legionary... |
| `caesar~1` | fuzzy match (one edit away: caesar, caeser...) |
| `title:plutarch AND rubicon` | pages from books whose file name or PDF title contains plutarch |
| `author:gibbon` | books whose PDF metadata author is Gibbon |

All matching happens **within a single page**. A phrase that is split across a page break is not found.

## REST API

All endpoints return JSON. Invalid queries return HTTP 400 with a `detail` message.

### `GET /api/search`: books, pages and paragraphs

| Parameter | Default | Max | Meaning |
|---|---|---|---|
| `q` | (required) | | Query |
| `offset` | `0` | | Index of the first book to return (paging over books) |
| `limit` | `20` | `200` | Books per response |
| `pagesPerBook` | `5` | `100` | Best matching pages returned per book |
| `snippetsPerPage` | `3` | `20` | Matching paragraphs returned per page |
| `maxSnippetChars` | `1000` | `20000` | Longer paragraphs are cut to a window around the match |

```json
{
  "query": "\"julius caesar\"",
  "totalBooks": 1312,
  "totalPages": 20418,
  "offset": 0, "limit": 20, "tookMs": 41,
  "books": [{
    "book": {"bookId": "1f3a...", "fileName": "Plutarch - Lives.pdf", "title": "...", "author": "...",
             "path": "D:\\Books\\Plutarch - Lives.pdf", "pageCount": 812, "status": "ok", "error": null},
    "score": 7.31,
    "matchingPages": 46,
    "pages": [{
      "page": 402,
      "score": 7.31,
      "snippets": [{
        "text": "In the spring Julius Caesar crossed the Rubicon with a single legion...",
        "highlighted": "In the spring **Julius Caesar** crossed the Rubicon with a single legion...",
        "highlights": [{"start": 14, "end": 27}]
      }]
    }]
  }]
}
```

Books are ordered by their best page's relevance. Within a book, pages are ordered by relevance.
`matchingPages` is the total number of matching pages in that book, even when only `pagesPerBook` are returned.

### `GET /api/search/books`: just the list of matching books

Same `q` and `offset`. `limit` defaults to 1000, max 10000. Returns `bookId`, `fileName`, `title`, `author` and
`matchingPages` for each book, without text. Use it for questions like "which books mention X at all".

### `GET /api/books/{bookId}`

Book metadata. For a PDF inside an archive, `archive` is the archive file and `archiveEntry` the path inside it,
preceded by the paths of any nested archives. For other PDFs these are `null` and `[]`.

### `GET /api/books/{bookId}/pages/{page}`

The full extracted text of one page (1-based), with paragraphs separated by blank lines. Pages without text
return an empty string.

### `GET /api/books/{bookId}/file`

The original PDF, served inline (a PDF inside an archive is extracted first). Append `#page=N` in a browser to
open it at a page.

### `GET /api/books/problems?status=failed|no_text`

Books that failed to parse (with their error), or that have no text layer (scans that need OCR). With
`status=failed`, archives that could not be opened are listed too.

### Index management

- `GET /api/index/status`: scan progress, counters, books and pages in the index, recent failures.
- `POST /api/index/scan`: start an incremental rescan (409 if one is already running).
- `POST /api/index/cancel`: stop the running scan after the books currently in progress.

## Project layout

```
src/main/java/org/morethanheroic/bookhost/
  BookhostApplication.java
  mcp/LibraryMcpTools.java            MCP tools (@McpTool), served at /mcp
  config/BookhostProperties.java      settings (bookhost.*)
  index/
    LuceneIndex.java                  IndexWriter + SearcherManager (near-real-time search)
    LibraryIndexer.java               folder scan, incremental diff, parallel indexing, status
    ArchiveReader.java                PDFs out of RAR/ZIP/7z (7-Zip engine), nested archives, volumes
    PdfTextExtractor.java             PDFBox page-by-page extraction, paragraph/hyphen handling
    BookAnalyzer.java                 tokenizer + lowercase + accent folding
    IndexFields.java                  index schema
  search/
    SearchService.java                query parsing, grouping by book, highlighting, page lookup
    ParagraphPassageFormatter.java    paragraph snippets with highlight ranges
    SearchModels.java                 JSON response records
  web/                                REST controllers, PdfFileResolver (serves PDFs, archive cache)
src/main/resources/static/index.html  search UI
src/test/java/.../LibrarySearchTest   indexing and search on generated PDFs
src/test/java/.../ArchiveIndexingTest deep folders, RAR5/ZIP, nested archives, serving, rescans
src/test/java/.../TestFiles           builds test PDFs, ZIPs, and RAR5 archives (store mode, per the RAR5 spec)
src/test/java/.../McpServerTest       boots the app: MCP protocol, REST, PDF download, web page
```

Tech: Spring Boot 4.2, Java 25, Lucene 10.6, PDFBox 3.0, Spring AI 2.1 (MCP server), sevenzipjbinding 26.06
(7-Zip engine). The executable jar enables native access for 7-Zip (`Enable-Native-Access` manifest attribute).
If you run the classes another way, pass `--enable-native-access=ALL-UNNAMED` to the JVM. Run the tests with `.\gradlew.bat test`.

## Known limitations

- No OCR. Image-only PDFs are listed under `/api/books/problems?status=no_text`.
- Matches cannot span page breaks.
- Paragraph detection depends on the PDF's layout. Some PDFs yield one paragraph per line, others whole-page
  blocks. Very long blocks are cut to `maxSnippetChars` around the match.
- A single pathological PDF can occupy an indexing thread for a long time. There is no per-file timeout.
- Archives are only processed when they are directly in the library folders, or nested inside other archives up
  to 3 levels. Multi-volume RARs are supported by the engine, but the tests do not cover them because no RAR tool
  was available to create test sets. Multi-volume sets nested inside another archive are not supported.
- There is no authentication, on the web page, the API or `/mcp`. Run it on a trusted machine or network: anyone
  who can reach it can search and download the PDFs.

## Roadmap

1. ~~MCP server~~ (done, see above). Next: tune the tools based on real research sessions.
2. Optional OCR (for example Tesseract) for `no_text` books.
3. Filters by folder, author or year, and sorting results by page order within a book.
4. Matches across page boundaries (overlapping page windows).
