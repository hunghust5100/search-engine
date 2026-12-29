package com.matrix.search.crawler.dto;

import com.matrix.search.crawler.model.CrawlState;
import lombok.Builder;
import lombok.Data;

import java.time.Instant;
import java.util.List;

/**
 * Snapshot of the current or most recent crawl run, returned by every crawler endpoint.
 */
@Data
@Builder
public class CrawlStatusResponse {

    private String runId;
    private boolean resumable;
    private boolean exportPending;
    private String exportRunId;
    private boolean snapshotReady;
    private String indexerState;
    private long unindexedDocuments;
    private CrawlState state;
    private Instant startedAt;
    private Instant finishedAt;

    private List<String> seedUrls;
    private List<String> allowedHosts;
    private List<String> blockedHosts;
    private int maxPages;
    private int maxDepth;
    private int threads;

    private long pagesCrawled;
    private long pagesFailed;
    private long pageFetchAttempts;
    private long interruptedFetchAttempts;
    private long pageRequestsBackedOff;
    private long pagesStored;
    private long pagesSkippedContent;
    private long pagesFailedPersistence;
    private long urlsDiscovered;
    private long urlsQueued;
    private long urlsSkippedRobots;
    private long urlsSkippedUnsuitable;

    private String message;
}
