package org.morethanheroic.bookhost.web;

import java.util.Map;

import org.morethanheroic.bookhost.index.IndexStatus;
import org.morethanheroic.bookhost.index.LibraryIndexer;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/index")
public class IndexController {

    private final LibraryIndexer indexer;

    public IndexController(LibraryIndexer indexer) {
        this.indexer = indexer;
    }

    @GetMapping("/status")
    public IndexStatus status() {
        return indexer.status();
    }

    /**
     * Starts an incremental scan of the library folders: new/changed PDFs are indexed, deleted ones removed.
     */
    @PostMapping("/scan")
    public ResponseEntity<Map<String, Object>> scan() {
        boolean started = indexer.startScan();
        return ResponseEntity.status(started ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT)
                .body(Map.of("started", started,
                        "message", started ? "Scan started" : "A scan is already running"));
    }

    @PostMapping("/cancel")
    public Map<String, Object> cancel() {
        indexer.cancelScan();
        return Map.of("message", "Cancel requested; books already being processed will finish first");
    }
}
