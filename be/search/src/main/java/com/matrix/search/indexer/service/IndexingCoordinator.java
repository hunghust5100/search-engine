package com.matrix.search.indexer.service;

import com.matrix.search.crawler.model.CrawlState;
import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.document.service.DocumentService;
import com.matrix.search.storage.CrawlSnapshotExporter;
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
import java.sql.SQLException;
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
    public enum State { IDLE, INDEXING, REBUILDING, EXPORTING, EXPORT_FAILED, FAILED }

    public record Status(State state, long totalDocuments, long indexedDocuments,
                         long unindexedDocuments, Instant lastCompletedAt, boolean exportPending) {}

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("lucene-indexer").factory());
    private final DocumentService documents;
    private final IndexerService indexer;
    private final CrawlSnapshotExporter snapshots;
    private final JdbcTemplate jdbc;
    private final Directory directory;
    private final int batchSize;
    private final long intervalMs;
    private volatile State state = State.IDLE;
    private volatile Instant lastCompletedAt;
    private boolean flushRequested;
    private volatile boolean exportPending;

    public IndexingCoordinator(DocumentService documents, IndexerService indexer, JdbcTemplate jdbc,
                               Directory directory, CrawlSnapshotExporter snapshots,
                               @Value("${app.search.indexer.batch-size:100}") int batchSize,
                               @Value("${app.search.indexer.interval-ms:10000}") long intervalMs) {
        if (batchSize < 1 || intervalMs < 1) {
            throw new IllegalArgumentException("Indexer batch-size and interval-ms must be positive");
        }
        this.documents = documents;
        this.indexer = indexer;
        this.snapshots = snapshots;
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
                        row.getLong(1) - row.getLong(2), lastCompletedAt, exportPending));
    }

    private boolean busy() {
        return state == State.INDEXING || state == State.REBUILDING || state == State.EXPORTING;
    }

    public synchronized boolean request(boolean rebuild) {
        if (busy() || worker.isShutdown()) {
            return false;
        }
        state = rebuild ? State.REBUILDING : State.INDEXING;
        worker.execute(() -> run(rebuild));
        return true;
    }

    public boolean isExportPending() {
        return exportPending;
    }

    public synchronized void crawlFinished(CrawlState outcome) {
        exportPending = outcome == CrawlState.COMPLETED;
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
                if (flushRequested) {
                    flushRequested = false;
                    rebuild = false;
                    state = State.INDEXING;
                    continue;
                }
                if (exportPending && result == State.IDLE) {
                    state = State.EXPORTING;
                    break;
                }
                state = result;
                exportPending = false;
                return;
            }
        }
        // A new crawl cannot start until the snapshot captures this completed run.
        try {
            if (Thread.currentThread().isInterrupted() || exists(false)) {
                throw new IllegalStateException("Final indexing did not finish");
            }
            snapshots.export();
            state = State.IDLE;
        } catch (IOException | SQLException | RuntimeException ex) {
            log.error("Could not export the completed crawl", ex);
            state = State.EXPORT_FAILED;
        } finally {
            exportPending = false;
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
