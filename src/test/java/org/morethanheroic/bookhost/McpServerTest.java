package org.morethanheroic.bookhost;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.morethanheroic.bookhost.index.LibraryIndexer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Boots the whole application and talks to it over HTTP: the MCP endpoint, the REST API, the PDF download
 * and the web page.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class McpServerTest {

    @TempDir
    static Path temp;

    @LocalServerPort
    int port;

    @Autowired
    LibraryIndexer indexer;

    private final HttpClient http = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("bookhost.library.folders", () -> temp.resolve("books").toString());
        registry.add("bookhost.index.path", () -> temp.resolve("index").toString());
    }

    @BeforeAll
    static void writeLibrary() throws IOException {
        Path books = Files.createDirectories(temp.resolve("books"));
        try (PDDocument document = new PDDocument()) {
            for (String text : new String[]{"Gaul is divided into three parts.", "Caesar crossed the Rubicon."}) {
                PDPage page = new PDPage();
                document.addPage(page);
                try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                    content.beginText();
                    content.setFont(new PDType1Font(Standard14Fonts.FontName.TIMES_ROMAN), 12);
                    content.newLineAtOffset(72, 700);
                    content.showText(text);
                    content.endText();
                }
            }
            document.save(books.resolve("Commentaries.pdf").toFile());
        }
    }

    @Test
    void servesMcpRestPdfAndWebPage() throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (indexer.status().booksInIndex() < 1 || indexer.status().scanning()) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(50);
        }

        String init = mcp("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",
                 "capabilities":{},"clientInfo":{"name":"test","version":"1"}}}""");
        assertThat(init).contains("\"name\":\"bookhost\"");

        String tools = mcp("""
                {"jsonrpc":"2.0","id":2,"method":"tools/list"}""");
        assertThat(tools).contains("search_library", "list_matching_books", "search_in_book", "read_pages",
                "get_book", "library_status");

        String result = mcp("""
                {"jsonrpc":"2.0","id":3,"method":"tools/call",
                 "params":{"name":"search_library","arguments":{"query":"rubicon"}}}""");
        assertThat(result).contains("Commentaries.pdf", "**Rubicon**", "\\\"page\\\":2", "#page=2");

        String invalid = mcp("""
                {"jsonrpc":"2.0","id":4,"method":"tools/call",
                 "params":{"name":"search_library","arguments":{"query":"\\"unclosed"}}}""");
        assertThat(invalid).contains("\"isError\":true", "Invalid query");

        String search = get("/api/search?q=gaul").body();
        assertThat(search).contains("\"totalBooks\":1");
        String bookId = search.replaceAll("(?s).*\"bookId\":\"([0-9a-f]+)\".*", "$1");

        HttpResponse<byte[]> pdf = http.send(HttpRequest.newBuilder(uri("/api/books/" + bookId + "/file")).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(pdf.statusCode()).isEqualTo(200);
        assertThat(pdf.headers().firstValue("Content-Type")).hasValue("application/pdf");
        assertThat(new String(pdf.body(), 0, 5)).isEqualTo("%PDF-");

        HttpResponse<String> page = get("/");
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("<title>Bookhost</title>");
    }

    private String mcp(String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }
}
