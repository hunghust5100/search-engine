package com.matrix.search.crawler.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Optional parameters for starting a crawl run. All fields are optional;
 * omitted values fall back to {@code app.search.crawler} configuration.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CrawlStartRequest {

    /** Seed URLs to start crawling from. Must belong to the allowed domain suffix. */
    private List<String> seedUrls;

    /** Maximum page fetch attempts in this run, including redirects and retries. */
    private Integer maxPages;

    /** Maximum link-follow depth (0 = seed pages only). */
    private Integer maxDepth;

    /** Number of parallel worker threads for this run. */
    private Integer threads;

    /** Exact hosts to crawl. Empty allows all hosts within the configured suffix. */
    private List<String> allowedHosts;

    /** Exact hosts to skip. Empty clears the configured blocklist for this run. */
    private List<String> blockedHosts;

    public CrawlStartRequest(List<String> seedUrls, Integer maxPages, Integer maxDepth, Integer threads) {
        this(seedUrls, maxPages, maxDepth, threads, null, null);
    }
}
