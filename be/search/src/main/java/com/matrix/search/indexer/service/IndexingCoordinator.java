package com.matrix.search.indexer.service;

import com.matrix.search.crawler.model.CrawlState;
import com.matrix.search.crawler.service.CrawlSessionStore;
import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.document.service.DocumentService;
import com.matrix.search.ranking.PageRankService;
import com.matrix.search.storage.CrawlSnapshotExporter;
import com.matrix.search.storage.MongoBackendLease;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.store.Directory;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.event.EventListener;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Serializes index writes. Searches continue to read the last Lucene commit. */
@Service
@Slf4j
@DependsOn("backendOwnerLock")
public class IndexingCoordinator {
    public enum State { IDLE, INDEXING, REBUILDING, EXPORTING, EXPORT_FAILED, FAILED }

    public record Status(State state, long totalDocuments, long indexedDocuments,
                         long unindexedDocuments, Instant lastCompletedAt, boolean exportPending,
                         String exportRunId, Instant countsAt) {}

    private record Counts(long total, long indexed, Instant sampledAt, long expiresAt) {}

    private static final Aggregation INDEX_COUNTS = Aggregation.newAggregation(
            Aggregation.group("indexed").count().as("count"));

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("lucene-indexer").factory());
    private final DocumentService documents;
    private final IndexerService indexer;
    private final CrawlSnapshotExporter snapshots;
    private final MongoTemplate mongo;
    private final CrawlSessionStore sessions;
    private final MongoBackendLease lease;
    private final PageRankService pageRank;
    private final Directory directory;
    private final int batchSize;
    private final long intervalMs;
    private final Object countsLock = new Object();
    private volatile Counts counts;
    private volatile State state = State.IDLE;
    private volatile Instant lastCompletedAt;
    private boolean flushRequested;
    private boolean rebuildFailed;

    public IndexingCoordinator(DocumentService documents, IndexerService indexer, MongoTemplate mongo,
                               Directory directory, CrawlSnapshotExporter snapshots,
                               CrawlSessionStore sessions, MongoBackendLease lease, PageRankService pageRank,
                               @Value("${app.search.indexer.batch-size:100}") int batchSize,
                               @Value("${app.search.indexer.interval-ms:10000}") long intervalMs) {
        if (batchSize < 1 || intervalMs < 1) {
            throw new IllegalArgumentException("Indexer batch-size and interval-ms must be positive");
        }
        this.documents = documents;
        this.indexer = indexer;
        this.snapshots = snapshots;
        this.mongo = mongo;
        this.sessions = sessions;
        this.lease = lease;
        this.pageRank = pageRank;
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
                // A restored MongoDB snapshot may have no matching Lucene directory.
                lease.runFenced(() -> mongo.updateMulti(indexed(true), new Update().set("indexed", false), WebDocument.class));
                counts = null;
            }
            if (isExportPending() || exists(false)) {
                request(false);
            } else {
                synchronized (this) {
                    if (state == State.FAILED && !rebuildFailed) {
                        state = State.IDLE;
                    }
                }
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
        return mongo.exists(indexed(indexed), WebDocument.class);
    }

    private static Query indexed(boolean indexed) {
        return Query.query(Criteria.where("indexed").is(indexed));
    }

    public Status status() {
        Counts sample = cachedCounts();
        Optional<String> pending = sessions.pendingExportRunId();
        return new Status(state, sample.total(), sample.indexed(), sample.total() - sample.indexed(),
                lastCompletedAt, pending.isPresent(), pending.orElse(null), sample.sampledAt());
    }

    private Counts cachedCounts() {
        synchronized (countsLock) {
            Counts sample = counts;
            if (sample != null && System.nanoTime() - sample.expiresAt() < 0) {
                return sample;
            }
            sample = readCounts();
            counts = sample;
            return sample;
        }
    }

    private Counts readCounts() {
        Instant sampledAt = Instant.now();
        long total = 0;
        long indexed = 0;
        for (Document group : mongo.aggregate(INDEX_COUNTS, WebDocument.COLLECTION, Document.class)) {
            long count = group.get("count", Number.class).longValue();
            total += count;
            if (Boolean.TRUE.equals(group.get("_id"))) {
                indexed = count;
            }
        }
        return new Counts(total, indexed, sampledAt, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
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
        return sessions.pendingExportRunId().isPresent();
    }

    public boolean isSnapshotPublished(String runId) {
        return snapshots.isPublished(runId);
    }

    public synchronized void crawlFinished(String runId, CrawlState outcome) {
        pageRank.requestRefresh();
        log.debug("Scheduling final index check for crawl {} ({})", runId, outcome);
        if (busy()) {
            flushRequested = true;
        } else {
            request(false);
        }
    }

    private void run(boolean rebuild) {
        Optional<String> pending;
        while (true) {
            try {
                lease.assertHeld();
                if (rebuild) {
                    indexer.reindexAll();
                    synchronized (this) {
                        rebuildFailed = false;
                    }
                    rebuild = false;
                }
                indexPending();
                pending = sessions.pendingExportRunId();
                // Completion may have committed during an ordinary indexing pass.
                if (pending.isPresent() && exists(false)) {
                    indexPending();
                }
                lastCompletedAt = Instant.now();
            } catch (RuntimeException ex) {
                log.error("Indexing failed. The indexer will retry pending work.", ex);
                synchronized (this) {
                    rebuildFailed |= rebuild;
                    state = State.FAILED;
                    flushRequested = false;
                }
                counts = null;
                return;
            }
            synchronized (this) {
                if (flushRequested) {
                    flushRequested = false;
                    rebuild = false;
                    state = State.INDEXING;
                    continue;
                }
                if (pending.isPresent()) {
                    state = State.EXPORTING;
                    break;
                }
                counts = null;
                state = rebuildFailed ? State.FAILED : State.IDLE;
                return;
            }
        }
        String runId = pending.orElseThrow();
        State result;
        try {
            if (Thread.currentThread().isInterrupted() || exists(false)) {
                throw new IllegalStateException("Final indexing did not finish");
            }
            snapshots.export(runId, lease::assertHeld);
            sessions.markExportComplete(runId);
            result = State.IDLE;
        } catch (IOException | RuntimeException ex) {
            log.error("Could not export completed crawl {}. The indexer will retry.", runId, ex);
            result = State.EXPORT_FAILED;
        }
        synchronized (this) {
            counts = null;
            state = result == State.IDLE && rebuildFailed ? State.FAILED : result;
            if (flushRequested) {
                flushRequested = false;
                request(false);
            }
        }
    }

    private void indexPending() {
        // Bound each pass even when the crawler keeps adding or updating documents.
        long remaining = mongo.count(indexed(false), WebDocument.class);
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
