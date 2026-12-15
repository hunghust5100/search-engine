package com.matrix.search.crawler.service;

import com.matrix.search.config.CrawlerConfig;
import com.matrix.search.crawler.dto.CrawlStartRequest;
import com.matrix.search.crawler.dto.CrawlStatusResponse;
import com.matrix.search.crawler.dto.RawCrawledPage;
import com.matrix.search.crawler.filter.UrlFilter;
import com.matrix.search.crawler.model.CrawlState;
import com.matrix.search.crawler.robots.RobotsTxtService;
import com.matrix.search.crawler.service.HostFrontier.Task;
import com.matrix.search.document.service.DocumentService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Multi-threaded crawler engine for hust.edu.vn and its subdomains.
 *
 * <p>Each crawl run owns a fixed worker pool that consumes a shared URL frontier.
 * Workers claim URLs atomically from a visited set, verify robots.txt permission,
 * throttle per-host fetches, fetch the page with Jsoup, hand the raw page to the
 * document module (when an implementation is registered) and enqueue newly
 * discovered in-domain links up to the configured depth. A supervisor thread
 * finalizes the run state once every worker has terminated.</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CrawlerServiceImpl implements CrawlerService {

    /** Hard upper bound for a single crawl run before workers are forcibly stopped. */
    private static final long MAX_CRAWL_DURATION_MINUTES = 120;

    /** Grace period after a forced pool shutdown. */
    private static final long FORCE_STOP_GRACE_SECONDS = 30;

    /** Maximum size (bytes) of a fetched page body. */
    private static final int MAX_BODY_SIZE_BYTES = 5 * 1024 * 1024;

    /** Upper bound for worker threads accepted from a start request. */
    private static final int MAX_THREADS = 64;

    private static final int MAX_REDIRECTS = 10;
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);
    private static final long DEFAULT_BACKOFF_MS = TimeUnit.MINUTES.toMillis(1);

    private static final AtomicInteger RUN_COUNTER = new AtomicInteger();

    private final CrawlerConfig config;
    private final UrlFilter urlFilter;
    private final RobotsTxtService robotsTxtService;
    private final ObjectProvider<DocumentService> documentService;

    /** Guards crawl lifecycle transitions (start/stop). */
    private final Object lifecycleLock = new Object();
    private volatile CrawlRun activeRun;
    private volatile CrawlRun lastFinishedRun;

    @Override
    public CrawlStatusResponse start(CrawlStartRequest request) {
        synchronized (lifecycleLock) {
            CrawlRun current = activeRun;
            if (current != null) {
                throw new IllegalStateException("A crawl is already running; stop it before starting a new one.");
            }
            CrawlRun run = createRun(request == null ? CrawlStartRequest.builder().build() : request);
            robotsTxtService.clearCache();
            activeRun = run;
            run.begin();
            log.info("Crawl started: seeds={}, maxPages={}, maxDepth={}, threads={}",
                    run.seeds, run.maxPages, run.maxDepth, run.threads);
            return snapshot(run);
        }
    }

    @Override
    public CrawlStatusResponse stop() {
        synchronized (lifecycleLock) {
            CrawlRun run = activeRun;
            if (run == null) {
                throw new IllegalStateException("No crawl is currently running.");
            }
            run.stop();
            return snapshot(run);
        }
    }

    @Override
    public CrawlStatusResponse status() {
        CrawlRun run = activeRun;
        if (run != null) {
            return snapshot(run);
        }
        CrawlRun last = lastFinishedRun;
        return last != null ? snapshot(last) : idleStatus();
    }

    /**
     * Stops any still-running crawl when the application shuts down.
     */
    @PreDestroy
    void shutdown() {
        synchronized (lifecycleLock) {
            if (activeRun != null) {
                activeRun.stop();
            }
        }
    }

    private CrawlRun createRun(CrawlStartRequest request) {
        List<String> seeds = resolveSeeds(request);
        if (seeds.isEmpty()) {
            throw new IllegalArgumentException(
                    "No valid seed URL belongs to *." + config.getAllowedDomainSuffix() + "; nothing to crawl.");
        }
        return new CrawlRun(seeds, resolveMaxPages(request), resolveMaxDepth(request), resolveThreads(request));
    }

    private List<String> resolveSeeds(CrawlStartRequest request) {
        List<String> requested = request.getSeedUrls() != null && !request.getSeedUrls().isEmpty()
                ? request.getSeedUrls()
                : config.getSeedUrls();
        LinkedHashSet<String> seeds = new LinkedHashSet<>();
        for (String seed : requested) {
            urlFilter.normalizeAndFilter(seed, null).ifPresentOrElse(
                    seeds::add,
                    () -> log.warn("Ignoring invalid or off-domain seed URL: {}", seed));
        }
        return List.copyOf(seeds);
    }

    private int resolveMaxPages(CrawlStartRequest request) {
        int requested = request.getMaxPages() == null ? config.getMaxPages() : request.getMaxPages();
        if (requested <= 0) {
            throw new IllegalArgumentException("maxPages must be a positive number.");
        }
        return requested;
    }

    private int resolveMaxDepth(CrawlStartRequest request) {
        int requested = request.getMaxDepth() == null ? config.getMaxDepth() : request.getMaxDepth();
        if (requested < 0) {
            throw new IllegalArgumentException("maxDepth must be zero or a positive number.");
        }
        return requested;
    }

    private int resolveThreads(CrawlStartRequest request) {
        int requested = request.getThreads() == null ? config.getThreads() : request.getThreads();
        if (requested <= 0 || requested > MAX_THREADS) {
            throw new IllegalArgumentException("threads must be between 1 and " + MAX_THREADS + ".");
        }
        return requested;
    }

    private CrawlStatusResponse snapshot(CrawlRun run) {
        return CrawlStatusResponse.builder()
                .state(run.state)
                .startedAt(run.startedAt)
                .finishedAt(run.finishedAt)
                .seedUrls(run.seeds)
                .maxPages(run.maxPages)
                .maxDepth(run.maxDepth)
                .threads(run.threads)
                .pagesCrawled(run.crawled.get())
                .pagesFailed(run.failed.get())
                .pageFetchAttempts(run.attempted.get())
                .pageRequestsBackedOff(run.backedOff.get())
                .pagesStored(run.stored.get())
                .pagesSkippedContent(run.contentSkipped.get())
                .pagesFailedPersistence(run.persistenceFailed.get())
                .urlsDiscovered(run.discovered.get())
                .urlsQueued(run.frontier.size())
                .urlsSkippedRobots(run.robotsSkipped.get())
                .message(describe(run))
                .build();
    }

    private CrawlStatusResponse idleStatus() {
        return CrawlStatusResponse.builder()
                .state(CrawlState.IDLE)
                .seedUrls(config.getSeedUrls())
                .maxPages(config.getMaxPages())
                .maxDepth(config.getMaxDepth())
                .threads(config.getThreads())
                .message("No crawl has been started yet.")
                .build();
    }

    private String describe(CrawlRun run) {
        return switch (run.state) {
            case RUNNING -> "Crawl in progress.";
            case STOPPING -> "Stop requested; workers are finishing their current fetches.";
            case COMPLETED -> "Crawl completed: %d pages fetched, %d failed."
                    .formatted(run.crawled.get(), run.failed.get());
            case STOPPED -> "Crawl stopped: %d pages fetched, %d failed."
                    .formatted(run.crawled.get(), run.failed.get());
            case FAILED -> "Crawl aborted by an unexpected internal error.";
            default -> "Crawl is idle.";
        };
    }

    private static long retryDelayMs(String retryAfter) {
        if (retryAfter == null || retryAfter.isBlank()) {
            return DEFAULT_BACKOFF_MS;
        }
        String value = retryAfter.trim();
        try {
            long seconds = Long.parseLong(value);
            return seconds >= 0 ? TimeUnit.SECONDS.toMillis(seconds) : DEFAULT_BACKOFF_MS;
        } catch (NumberFormatException ignored) {
            try {
                Instant resumeAt = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                return Math.max(0L, Duration.between(Instant.now(), resumeAt).toMillis());
            } catch (DateTimeParseException invalidDate) {
                return DEFAULT_BACKOFF_MS;
            }
        }
    }

    private static long boundedDelay(long delayMs) {
        // Longer delays outlive the run and need not be converted into a nanosecond deadline.
        return Math.min(delayMs, TimeUnit.MINUTES.toMillis(MAX_CRAWL_DURATION_MINUTES + 1));
    }

    /**
     * A single crawl run: its own frontier, visited set, counters, worker pool and supervisor.
     */
    private final class CrawlRun {

        final List<String> seeds;
        final int maxPages;
        final int maxDepth;
        final int threads;

        final HostFrontier frontier = new HostFrontier();
        final Set<String> visited = ConcurrentHashMap.newKeySet();
        final AtomicInteger attempted = new AtomicInteger();
        final AtomicInteger crawled = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();
        final AtomicInteger backedOff = new AtomicInteger();
        final AtomicInteger stored = new AtomicInteger();
        final AtomicInteger contentSkipped = new AtomicInteger();
        final AtomicInteger persistenceFailed = new AtomicInteger();
        final AtomicInteger discovered = new AtomicInteger();
        final AtomicInteger robotsSkipped = new AtomicInteger();
        final AtomicBoolean stopRequested = new AtomicBoolean();

        final Instant startedAt = Instant.now();
        volatile Instant finishedAt;
        volatile CrawlState state = CrawlState.RUNNING;

        private final ExecutorService workers;
        private final Thread supervisor;

        CrawlRun(List<String> seeds, int maxPages, int maxDepth, int threads) {
            this.seeds = seeds;
            this.maxPages = maxPages;
            this.maxDepth = maxDepth;
            this.threads = threads;
            this.workers = Executors.newFixedThreadPool(threads);
            this.supervisor = new Thread(this::supervise, "crawl-supervisor-" + RUN_COUNTER.incrementAndGet());
            for (String seed : seeds) {
                enqueue(new Task(seed, 0, 0));
            }
        }

        void begin() {
            for (int i = 0; i < threads; i++) {
                workers.submit(this::workerLoop);
            }
            supervisor.start();
        }

        void stop() {
            if (state == CrawlState.RUNNING) {
                state = CrawlState.STOPPING;
            }
            stopRequested.set(true);
            workers.shutdownNow();
            log.info("Crawl stop requested");
        }

        /**
         * Waits for every worker to terminate, then finalizes the run state.
         */
        private void supervise() {
            RuntimeException failure = null;
            workers.shutdown();
            try {
                if (!workers.awaitTermination(MAX_CRAWL_DURATION_MINUTES, TimeUnit.MINUTES)) {
                    log.warn("Crawl exceeded {} minutes; forcing stop", MAX_CRAWL_DURATION_MINUTES);
                    synchronized (lifecycleLock) {
                        stop();
                    }
                    while (!workers.awaitTermination(FORCE_STOP_GRACE_SECONDS, TimeUnit.SECONDS)) {
                        log.warn("Waiting for interrupted crawl workers to finish");
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stopRequested.set(true);
                workers.shutdownNow();
            } catch (RuntimeException e) {
                failure = e;
                log.error("Crawl supervisor failed unexpectedly", e);
                workers.shutdownNow();
            }
            synchronized (lifecycleLock) {
                finishedAt = Instant.now();
                state = failure != null
                        ? CrawlState.FAILED
                        : stopRequested.get() ? CrawlState.STOPPED : CrawlState.COMPLETED;
                lastFinishedRun = this;
                activeRun = null;
            }
            log.info("Crawl finished in state {}: crawled={}, failed={}, skippedByRobots={}",
                    state, crawled.get(), failed.get(), robotsSkipped.get());
        }

        private void workerLoop() {
            while (!stopRequested.get() && attempted.get() < maxPages) {
                Task task;
                try {
                    task = frontier.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (task == null) {
                    break;
                }
                try {
                    process(task);
                } catch (RuntimeException e) {
                    failed.incrementAndGet();
                    log.warn("Unexpected error while crawling {}", task.url(), e);
                } finally {
                    frontier.complete(task);
                }
            }
        }

        private void process(Task task) {
            if (stopRequested.get() || attempted.get() >= maxPages) {
                return;
            }
            if (config.isRespectRobotsTxt() && !robotsTxtService.isAllowed(task.url())) {
                robotsSkipped.incrementAndGet();
                log.debug("robots.txt disallows {}", task.url());
                return;
            }
            if (stopRequested.get() || Thread.currentThread().isInterrupted()) {
                return;
            }
            // Claim a page-fetch budget slot atomically.
            int previousAttempts = attempted.getAndUpdate(count -> count < maxPages ? count + 1 : count);
            if (previousAttempts >= maxPages) {
                return;
            }
            if (previousAttempts + 1 == maxPages) {
                frontier.finishTaking();
            }

            long robotsDelay = config.isRespectRobotsTxt() ? robotsTxtService.crawlDelayMs(task.url()) : 0L;
            long delayMs = Math.max(config.getDelayMs(), robotsDelay);
            frontier.fetched(task, boundedDelay(delayMs));

            try {
                Connection.Response response = Jsoup.connect(task.url())
                        .userAgent(config.getUserAgent())
                        .timeout(config.getTimeoutMs())
                        .ignoreHttpErrors(true)
                        .ignoreContentType(true)
                        .followRedirects(false)
                        .maxBodySize(MAX_BODY_SIZE_BYTES)
                        .execute();
                handleResponse(task, response);
            } catch (IOException | IllegalArgumentException e) {
                failed.incrementAndGet();
                log.debug("Fetch failed for {}: {}", task.url(), e.getMessage());
            }
        }

        private void handleResponse(Task task, Connection.Response response) throws IOException {
            int status = response.statusCode();
            String contentType = response.contentType();
            String mediaType = contentType == null ? "" : contentType.split(";", 2)[0].trim();
            if (REDIRECT_STATUSES.contains(status)) {
                response.bodyStream().close();
                enqueueRedirect(task, response.header("Location"));
                return;
            }
            String retryAfter = response.header("Retry-After");
            if (status == 429 || (status == 503 && retryAfter != null)) {
                response.bodyStream().close();
                long delayMs = retryDelayMs(retryAfter);
                frontier.deferAfterBackoff(task, boundedDelay(delayMs));
                backedOff.incrementAndGet();
                failed.incrementAndGet();
                log.debug("Backing off {} after HTTP {} for {} ms", task.host(), status, delayMs);
                return;
            }
            if (status < 200 || status >= 300 || status == 206
                    || (!mediaType.equalsIgnoreCase("text/html")
                        && !mediaType.equalsIgnoreCase("application/xhtml+xml"))) {
                response.bodyStream().close();
                failed.incrementAndGet();
                log.debug("Response skipped for {}: HTTP {}, media type {}", task.url(), status, mediaType);
                return;
            }

            String rawHtml = response.readBody();
            if (response.isTruncated()) {
                failed.incrementAndGet();
                log.debug("Response exceeded body limit for {}", task.url());
                return;
            }
            Document doc = response.parse();
            crawled.incrementAndGet();
            publish(task, rawHtml, status);
            enqueueLinks(doc, task.depth());
        }

        private void enqueueRedirect(Task task, String location) {
            Optional<String> target = urlFilter.normalizeAndFilter(location, task.url());
            if (target.isEmpty() || task.redirects() >= MAX_REDIRECTS) {
                failed.incrementAndGet();
                log.debug("Redirect target rejected for {}: {}", task.url(), location);
                return;
            }
            // Schedule the target like any other URL so scope, robots, pacing and deduplication all apply.
            enqueue(new Task(target.get(), task.depth(), task.redirects() + 1));
        }

        /**
         * Hands the fetched page to the document module when its implementation is registered.
         */
        private void publish(Task task, String rawHtml, int httpStatus) {
            RawCrawledPage page = RawCrawledPage.builder()
                    .url(task.url())
                    .subdomain(task.host())
                    .rawHtml(rawHtml)
                    .httpStatus(httpStatus)
                    .crawledAt(Instant.now())
                    .build();
            try {
                DocumentService handler = documentService.getIfAvailable();
                if (handler == null) {
                    log.debug("No DocumentService implementation registered; skipping persistence for {}", task.url());
                    return;
                }
                if (handler.saveOrUpdateFromCrawl(page) != null) {
                    stored.incrementAndGet();
                } else {
                    contentSkipped.incrementAndGet();
                    log.debug("No searchable content at {}", task.url());
                }
            } catch (RuntimeException e) {
                persistenceFailed.incrementAndGet();
                log.warn("Document module rejected {}: {}", task.url(), e.getMessage());
            }
        }

        private void enqueueLinks(Document doc, int currentDepth) {
            if (currentDepth >= maxDepth) {
                return;
            }
            for (Element link : doc.select("a[href]")) {
                if (stopRequested.get()) {
                    return;
                }
                String absolute = link.absUrl("href");
                if (absolute.isEmpty()) {
                    continue;
                }
                urlFilter.normalizeAndFilter(absolute, null)
                        .ifPresent(url -> enqueue(new Task(url, currentDepth + 1, 0)));
            }
        }

        private void enqueue(Task task) {
            if (!stopRequested.get() && visited.add(task.url())) {
                discovered.incrementAndGet();
                frontier.offer(task);
            }
        }

    }
}
