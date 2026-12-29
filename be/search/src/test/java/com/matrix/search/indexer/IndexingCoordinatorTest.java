package com.matrix.search.indexer;

import com.matrix.search.crawler.model.CrawlState;
import com.matrix.search.crawler.service.CrawlSessionStore;
import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.document.service.DocumentService;
import com.matrix.search.indexer.service.IndexerService;
import com.matrix.search.indexer.service.IndexingCoordinator;
import com.matrix.search.indexer.service.IndexingCoordinator.State;
import com.matrix.search.indexer.web.IndexController;
import com.matrix.search.ranking.PageRankService;
import com.matrix.search.storage.CrawlSnapshotExporter;
import com.matrix.search.storage.MongoBackendLease;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class IndexingCoordinatorTest {
    private static final String RUN_ID = "a816ba68-5cdf-4b9f-83c9-8bdc9a82ed27";
    private final MongoTemplate mongo = mock(MongoTemplate.class);
    private final AtomicBoolean indexed = new AtomicBoolean();
    private final AtomicReference<String> pendingExport = new AtomicReference<>();
    private final DocumentService documents = mock(DocumentService.class);
    private final IndexerService writer = mock(IndexerService.class);
    private final CrawlSnapshotExporter snapshots = mock(CrawlSnapshotExporter.class);
    private final CrawlSessionStore sessions = mock(CrawlSessionStore.class);
    private final MongoBackendLease lease = mock(MongoBackendLease.class);
    private final PageRankService pageRank = mock(PageRankService.class);
    private final ByteBuffersDirectory directory = new ByteBuffersDirectory();
    private final IndexingCoordinator coordinator =
            new IndexingCoordinator(documents, writer, mongo, directory, snapshots, sessions, lease, pageRank, 25, 100);
    private final IndexController api = new IndexController(coordinator);
    private final List<WebDocument> batch = List.of(new WebDocument());

    @BeforeEach
    void setup() {
        when(sessions.pendingExportRunId()).thenAnswer(call -> Optional.ofNullable(pendingExport.get()));
        doAnswer(call -> {
            pendingExport.compareAndSet(call.getArgument(0), null);
            return null;
        }).when(sessions).markExportComplete(RUN_ID);
        Query pending = Query.query(Criteria.where("indexed").is(false));
        when(mongo.count(pending, WebDocument.class)).thenAnswer(call -> indexed.get() ? 0L : 1L);
        when(mongo.exists(pending, WebDocument.class)).thenAnswer(call -> !indexed.get());
        when(mongo.aggregate(any(Aggregation.class), eq(WebDocument.COLLECTION), eq(Document.class)))
                .thenAnswer(call -> new AggregationResults<>(
                        List.of(new Document("_id", indexed.get()).append("count", 1)), new Document()));
        when(documents.findUnindexedDocuments(1)).thenReturn(batch);
    }

    @AfterEach
    void close() throws IOException {
        coordinator.close();
        directory.close();
    }

    @Test
    void finalCrawlFlushIsPreservedWhenAnotherJobIsRunning() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            resume.await(10, TimeUnit.SECONDS);
            return null;
        }).doAnswer(call -> {
            indexed.set(true);
            return null;
        }).when(writer).indexBatch(batch);

        assertThat(api.pending().getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(api.rebuild().getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            pendingExport.set(RUN_ID);
            coordinator.crawlFinished(RUN_ID, CrawlState.COMPLETED);
            assertThat(coordinator.isExportPending()).isTrue();
            verifyNoInteractions(snapshots);
        } finally {
            resume.countDown();
        }
        await().until(() -> api.status().state() == State.IDLE);
        verify(writer, times(2)).indexBatch(batch);
        verify(snapshots).export(eq(RUN_ID), any(Runnable.class));
        verify(pageRank).requestRefresh();
        assertThat(coordinator.isExportPending()).isFalse();
        assertThat(api.status().indexedDocuments()).isOne();
    }

    @Test
    void failedBatchCanBeRetriedWithoutLosingTheSnapshotObligation() throws IOException {
        doThrow(new IllegalStateException("Simulated write failure")).doAnswer(call -> {
            indexed.set(true);
            return null;
        }).when(writer).indexBatch(batch);
        pendingExport.set(RUN_ID);
        coordinator.crawlFinished(RUN_ID, CrawlState.COMPLETED);
        await().until(() -> api.status().state() == State.FAILED);
        assertThat(coordinator.isExportPending()).isTrue();
        assertThat(api.status().unindexedDocuments()).isOne();
        assertThat(api.pending().getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        await().until(() -> api.status().state() == State.IDLE);
        assertThat(api.status().indexedDocuments()).isOne();
        verify(snapshots).export(eq(RUN_ID), any(Runnable.class));
    }

    @Test
    void stoppedOrFailedCrawlAndManualIndexingLeaveSnapshotsAlone() {
        indexed.set(true);
        for (CrawlState outcome : List.of(CrawlState.STOPPED, CrawlState.FAILED)) {
            coordinator.crawlFinished(RUN_ID, outcome);
            await().until(() -> api.status().state() == State.IDLE);
        }
        api.rebuild();
        await().until(() -> api.status().state() == State.IDLE);
        verifyNoInteractions(snapshots);
    }

    @Test
    void startupFindsPendingSnapshotAndAutomaticallyRetriesPublication() throws Exception {
        indexed.set(true);
        pendingExport.set(RUN_ID);
        doThrow(new IOException("Snapshot locked")).doNothing().when(snapshots)
                .export(eq(RUN_ID), any(Runnable.class));
        coordinator.start();
        await().until(() -> !coordinator.isExportPending() && api.status().state() == State.IDLE);
        verify(snapshots, times(2)).export(eq(RUN_ID), any(Runnable.class));
        verify(sessions).markExportComplete(RUN_ID);
        assertThat(api.status().indexedDocuments()).isOne();
    }
}
