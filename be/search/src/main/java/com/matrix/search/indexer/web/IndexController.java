package com.matrix.search.indexer.web;

import com.matrix.search.indexer.service.IndexingCoordinator;
import com.matrix.search.indexer.service.IndexingCoordinator.Status;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/index")
@RequiredArgsConstructor
public class IndexController {
    private final IndexingCoordinator indexing;

    @GetMapping("/status")
    public Status status() {
        return indexing.status();
    }

    @PostMapping("/pending")
    public ResponseEntity<Status> pending() {
        return submit(false);
    }

    @PostMapping("/rebuild")
    public ResponseEntity<Status> rebuild() {
        return submit(true);
    }

    private ResponseEntity<Status> submit(boolean rebuild) {
        boolean accepted = indexing.request(rebuild);
        return ResponseEntity.status(accepted ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT).body(indexing.status());
    }
}
