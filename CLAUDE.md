# Bookhost

Read `README.md` first: it explains why this project exists and how it works.

In short, this is a Spring Boot + Lucene + PDFBox full-text search over a personal PDF library (about 100k books).
Its purpose is the built-in **MCP server** (`/mcp`, `mcp/LibraryMcpTools.java`) that lets AI models do research
across thousands of books: search, get book, page and paragraph hits, and read pages. The same server hosts a
search web page (`static/index.html`) and serves the PDFs. Design API changes with model consumers in mind: precise citations
(book + page), compact responses and stable ids.

- Build: `.\gradlew.bat bootJar`. Test: `.\gradlew.bat test`. Java 25 and Gradle 9 (wrapper).
- Index schema: `index/IndexFields.java`. Every field must have the same schema in all documents (e.g. `bookId`
  has sorted doc values on both book and page documents), or Lucene throws when you add a document.
- Changing the analyzer or the schema requires deleting `data/index` and reindexing.
