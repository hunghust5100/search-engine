package com.matrix.search.indexer;

import com.matrix.search.crawler.model.CrawlState;
import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.document.service.DocumentService;
import com.matrix.search.indexer.service.IndexerService;
import com.matrix.search.indexer.service.IndexingCoordinator;
import com.matrix.search.indexer.service.IndexingCoordinator.State;
import com.matrix.search.indexer.web.IndexController;
import com.matrix.search.storage.CrawlSnapshotExporter;
import org.apache.lucene.store.Directory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class IndexingCoordinatorTest {
    private final SingleConnectionDataSource database = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
    private final JdbcTemplate jdbc = new JdbcTemplate(database);
    private final DocumentService documents = mock(DocumentService.class);
    private final IndexerService writer = mock(IndexerService.class);
    private final CrawlSnapshotExporter snapshots = mock(CrawlSnapshotExporter.class);
    private final IndexingCoordinator coordinator =
            new IndexingCoordinator(documents, writer, jdbc, mock(Directory.class), snapshots, 25, 10_000);
    private final IndexController api = new IndexController(coordinator);
    private final List<WebDocument> batch = List.of(new WebDocument());

    @BeforeEach
    void setup() {
        jdbc.execute("CREATE TABLE web_documents (indexed INTEGER)");
        jdbc.update("INSERT INTO web_documents VALUES (0)");
        when(documents.findUnindexedDocuments(1)).thenReturn(batch);
    }

    @AfterEach
    void close() {
        coordinator.close();
        database.destroy();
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
            jdbc.update("UPDATE web_documents SET indexed = 1");
            return null;
        }).when(writer).indexBatch(batch);

        assertThat(api.pending().getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(api.rebuild().getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            coordinator.crawlFinished(CrawlState.COMPLETED);
            assertThat(coordinator.isExportPending()).isTrue();
            verifyNoInteractions(snapshots);
        } finally {
            resume.countDown();
        }
        await().until(() -> api.status().state() == State.IDLE);
        verify(writer, times(2)).indexBatch(batch);
        verify(snapshots).export();
        assertThat(coordinator.isExportPending()).isFalse();
        assertThat(api.status().indexedDocuments()).isOne();
    }

    @Test
    void failedBatchCanBeRetried() {
        doThrow(new IllegalStateException("Simulated write failure")).doAnswer(call -> {
            jdbc.update("UPDATE web_documents SET indexed = 1");
            return null;
        }).when(writer).indexBatch(batch);
        coordinator.crawlFinished(CrawlState.COMPLETED);
        await().until(() -> api.status().state() == State.FAILED);
        assertThat(coordinator.isExportPending()).isFalse();
        assertThat(api.status().unindexedDocuments()).isOne();
        assertThat(api.pending().getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        await().until(() -> api.status().state() == State.IDLE);
        assertThat(api.status().indexedDocuments()).isOne();
        verifyNoInteractions(snapshots);
    }

    @Test
    void stoppedOrFailedCrawlAndManualIndexingLeaveSnapshotsAlone() {
        jdbc.update("UPDATE web_documents SET indexed = 1");
        for (CrawlState outcome : List.of(CrawlState.STOPPED, CrawlState.FAILED)) {
            coordinator.crawlFinished(outcome);
            await().until(() -> api.status().state() == State.IDLE);
        }
        api.rebuild();
        await().until(() -> api.status().state() == State.IDLE);
        verifyNoInteractions(snapshots);
    }

    @Test
    void exportFailureDoesNotUndoIndexingOrBlockTheNextCrawl() throws Exception {
        jdbc.update("UPDATE web_documents SET indexed = 1");
        doThrow(new IOException("Snapshot locked")).when(snapshots).export();
        coordinator.crawlFinished(CrawlState.COMPLETED);
        await().until(() -> api.status().state() == State.EXPORT_FAILED);
        assertThat(coordinator.isExportPending()).isFalse();
        assertThat(api.status().indexedDocuments()).isOne();
    }
}
