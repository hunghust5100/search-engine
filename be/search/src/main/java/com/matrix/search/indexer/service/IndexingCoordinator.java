package com.matrix.search.indexer.service;

import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.document.service.DocumentService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.store.Directory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Serializes index writes. Searches continue to read the last Lucene commit. */
@Service
@Slf4j
@DependsOn("sqliteOwnerLock")
public class IndexingCoordinator {
    public enum State { IDLE, INDEXING, REBUILDING, FAILED }

    public record Status(State state, long totalDocuments, long indexedDocuments,
                         long unindexedDocuments, Instant lastCompletedAt) {}

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("lucene-indexer").factory());
    private final DocumentService documents;
    private final IndexerService indexer;
    private final JdbcTemplate jdbc;
    private final Directory directory;
    private final int batchSize;
    private final long intervalMs;
    private volatile State state = State.IDLE;
    private volatile Instant lastCompletedAt;
    private boolean flushRequested;

    public IndexingCoordinator(DocumentService documents, IndexerService indexer, JdbcTemplate jdbc,
                               Directory directory, @Value("${app.search.indexer.batch-size:25}") int batchSize,
                               @Value("${app.search.indexer.interval-ms:10000}") long intervalMs) {
        if (batchSize < 1 || intervalMs < 1) {
            throw new IllegalArgumentException("Indexer batch-size and interval-ms must be positive");
        }
        this.documents = documents;
        this.indexer = indexer;
        this.jdbc = jdbc;
        this.directory = directory;
        this.batchSize = batchSize;
        this.intervalMs = intervalMs;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        worker.scheduleWithFixedDelay(this::checkPending, 0, intervalMs, TimeUnit.MILLISECONDS);
    }

    private void checkPending() {
        try {
            if (!DirectoryReader.indexExists(directory) && exists(true)) {
                // A restored SQLite snapshot may have no matching Lucene directory.
                jdbc.update("UPDATE web_documents SET indexed = 0 WHERE indexed = 1");
            }
            if (exists(false)) {
                request(false);
            }
        } catch (IOException | RuntimeException ex) {
            log.error("Unable to check for pending documents", ex);
            synchronized (this) {
                if (!busy()) {
                    state = State.FAILED;
                }
            }
        }
    }

    private boolean exists(boolean indexed) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM web_documents WHERE indexed = ?)", Boolean.class, indexed));
    }

    public Status status() {
        return jdbc.queryForObject("SELECT COUNT(*), COALESCE(SUM(indexed), 0) FROM web_documents",
                (row, n) -> new Status(state, row.getLong(1), row.getLong(2),
                        row.getLong(1) - row.getLong(2), lastCompletedAt));
    }

    private boolean busy() {
        return state == State.INDEXING || state == State.REBUILDING;
    }

    public synchronized boolean request(boolean rebuild) {
        if (busy() || worker.isShutdown()) {
            return false;
        }
        state = rebuild ? State.REBUILDING : State.INDEXING;
        worker.execute(() -> run(rebuild));
        return true;
    }

    public synchronized void crawlFinished() {
        // A running rebuild or batch may already have taken its final database snapshot.
        if (busy()) {
            flushRequested = true;
        } else {
            request(false);
        }
    }

    private void run(boolean rebuild) {
        while (true) {
            State result = State.IDLE;
            try {
                if (rebuild) {
                    indexer.reindexAll();
                }
                indexPending();
                lastCompletedAt = Instant.now();
            } catch (RuntimeException ex) {
                log.error("Indexing failed. Uncommitted documents remain pending.", ex);
                result = State.FAILED;
            }
            synchronized (this) {
                if (!flushRequested) {
                    state = result;
                    return;
                }
                flushRequested = false;
                rebuild = false;
                state = State.INDEXING;
            }
        }
    }

    private void indexPending() {
        // Bound each pass even when the crawler keeps adding or updating documents.
        long remaining = status().unindexedDocuments();
        while (remaining > 0 && !Thread.currentThread().isInterrupted()) {
            List<WebDocument> batch = documents.findUnindexedDocuments((int) Math.min(remaining, batchSize));
            if (batch.isEmpty()) {
                break;
            }
            indexer.indexBatch(batch);
            remaining -= batch.size();
        }
    }

    @PreDestroy
    public void close() {
        synchronized (this) {
            worker.shutdown();
        }
        try {
            if (!worker.awaitTermination(30, TimeUnit.SECONDS)) {
                worker.shutdownNow();
            }
        } catch (InterruptedException e) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
