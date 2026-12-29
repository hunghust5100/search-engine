package com.matrix.search.crawler.service;

import com.matrix.search.config.CrawlerConfig;
import com.matrix.search.crawler.domain.DomainInventory;
import com.matrix.search.crawler.domain.DomainOutcome;
import com.matrix.search.crawler.domain.DomainPolicy;
import com.matrix.search.crawler.dto.CrawlStartRequest;
import com.matrix.search.crawler.dto.CrawlStatusResponse;
import com.matrix.search.crawler.dto.RawCrawledPage;
import com.matrix.search.crawler.filter.UrlFilter;
import com.matrix.search.crawler.model.CrawlState;
import com.matrix.search.crawler.robots.RobotsTxtService;
import com.matrix.search.crawler.robots.RobotsTxtService.Decision;
import com.matrix.search.crawler.service.CrawlSessionStore.Result;
import com.matrix.search.crawler.service.CrawlSessionStore.Session;
import com.matrix.search.crawler.service.CrawlSessionStore.Settings;
import com.matrix.search.crawler.service.HostFrontier.Task;
import com.matrix.search.document.service.DocumentService;
import com.matrix.search.indexer.service.IndexingCoordinator;
import com.matrix.search.ranking.PageRankService;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs one crawl session at a time using a durable queue and a per-host scheduler. */
@Service
@RequiredArgsConstructor
@Slf4j
public class CrawlerServiceImpl implements CrawlerService {

    private static final long FORCE_STOP_GRACE_SECONDS = 30;
    private static final int MAX_BODY_SIZE_BYTES = 5 * 1024 * 1024;
    private static final int MAX_THREADS = 64;
    private static final int MAX_REDIRECTS = 10;
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);
    private static final long DEFAULT_BACKOFF_MS = TimeUnit.MINUTES.toMillis(1);

    static boolean countsForRank(Element link, String target, String source) {
        return !target.equals(source)
                && link.closest("nav, header, footer, aside, [role=navigation]") == null
                && !link.is("[rel~=\\b(?i:nofollow)\\b]");
    }

    private final CrawlerConfig config;
    private final UrlFilter urlFilter;
    private final RobotsTxtService robotsTxtService;
    private final ObjectProvider<DocumentService> documentService;
    private final CrawlSessionStore sessions;
    private final DomainInventory inventory;
    private final IndexingCoordinator indexing;
    private final PageRankService pageRank;

    private final Object lifecycleLock = new Object();
    private CrawlRun activeRun;
    private boolean shuttingDown;

    @Override
    public CrawlStatusResponse start(CrawlStartRequest request) {
        synchronized (lifecycleLock) {
            requireInactive();
            CrawlStartRequest effective = request == null ? CrawlStartRequest.builder().build() : request;
            DomainPolicy policy = DomainPolicy.resolve(config, effective);
            boolean explicitSeeds = effective.getSeedUrls() != null && !effective.getSeedUrls().isEmpty();
            List<String> requested = explicitSeeds ? effective.getSeedUrls() : config.getSeedUrls();
            Set<String> hosts = new LinkedHashSet<>();
            Set<String> seeds = new LinkedHashSet<>();
            selectSeeds(requested, policy, hosts, seeds);
            if (seeds.isEmpty() && !explicitSeeds) {
                selectSeeds(policy.allowedHosts().stream().sorted().map(host -> "https://" + host).toList(),
                        policy, hosts, seeds);
            }
            if (seeds.isEmpty()) {
                throw new IllegalArgumentException("No valid seed URL matches the crawl scope.");
            }
            Settings settings = new Settings(List.copyOf(seeds), resolveMaxPages(effective),
                    resolveMaxDepth(effective), resolveThreads(effective), config.getAllowedDomainSuffix(),
                    config.isRespectRobotsTxt(), config.getDelayMs(), config.getTimeoutMs(),
                    config.getUserAgent(), policy);
            return launch(new CrawlRun(sessions.create(settings, hosts), settings), false);
        }
    }

    private void selectSeeds(List<String> requested, DomainPolicy policy, Set<String> hosts, Set<String> seeds) {
        for (String seed : requested) {
            urlFilter.normalizeAndFilter(seed, null).ifPresent(url -> {
                Task task = new Task(url, 0, 0);
                hosts.add(task.host());
                if (policy.allows(task.host())) {
                    seeds.add(task.url());
                }
            });
        }
    }

    @Override
    public CrawlStatusResponse resume() {
        synchronized (lifecycleLock) {
            requireInactive();
            Session last = sessions.latest();
            if (last == null || !last.status().isResumable()) {
                throw new IllegalStateException("No crawl session is available to resume.");
            }
            return launch(new CrawlRun(last.id(), last.settings()), true);
        }
    }

    private void requireInactive() {
        if (indexing.isExportPending()) {
            throw new IllegalStateException("The previous crawl is finishing its index and snapshots.");
        }
        if (shuttingDown || activeRun != null) {
            throw new IllegalStateException("A crawl cannot be started while another run is active or the app is shutting down.");
        }
    }

    private CrawlStatusResponse launch(CrawlRun run, boolean resume) {
        sessions.loadFrontier(run.id, run.frontier);
        if (resume) {
            sessions.resume(run.id);
        }
        CrawlStatusResponse accepted = status();
        robotsTxtService.clearCache();
        activeRun = run;
        run.begin();
        log.info("Crawl session {} began with seeds={}, maxPages={}, maxDepth={}, threads={}",
                run.id, run.settings.seeds(), run.settings.maxPages(), run.settings.maxDepth(), run.settings.threads());
        return accepted;
    }

    @Override
    public CrawlStatusResponse stop() {
        synchronized (lifecycleLock) {
            if (activeRun == null) {
                throw new IllegalStateException("No crawl is currently running.");
            }
            activeRun.requestStop();
            return status();
        }
    }

    @Override
    public CrawlStatusResponse status() {
        Session last = sessions.latest();
        if (last == null) {
            return CrawlStatusResponse.builder()
                    .state(CrawlState.IDLE)
                    .seedUrls(config.getSeedUrls())
                    .allowedHosts(config.getAllowedHosts())
                    .blockedHosts(config.getBlockedHosts())
                    .maxPages(config.getMaxPages())
                    .maxDepth(config.getMaxDepth())
                    .threads(config.getThreads())
                    .message("No crawl has been started yet.")
                    .build();
        }
        CrawlStatusResponse status = last.status();
        status.setMessage(switch (status.getState()) {
            case RUNNING -> "Crawl in progress.";
            case STOPPING -> "Stop requested. Workers are finishing their current fetches.";
            case COMPLETED -> "Crawl completed with %d pages fetched and %d failed."
                    .formatted(status.getPagesCrawled(), status.getPagesFailed());
            case STOPPED -> "Crawl stopped with %d pages fetched and %d failed."
                    .formatted(status.getPagesCrawled(), status.getPagesFailed());
            case FAILED -> "Crawl aborted by an unexpected internal error.";
            case IDLE -> "Crawl is idle.";
        });
        return status;
    }

    @PreDestroy
    void shutdown() {
        CrawlRun run;
        synchronized (lifecycleLock) {
            shuttingDown = true;
            run = activeRun;
            if (run == null) {
                return;
            }
            run.requestStop();
        }
        try {
            run.supervisor.join(TimeUnit.SECONDS.toMillis(FORCE_STOP_GRACE_SECONDS));
            if (run.supervisor.isAlive()) {
                run.workers.shutdownNow();
                run.supervisor.join(TimeUnit.SECONDS.toMillis(FORCE_STOP_GRACE_SECONDS));
            }
        } catch (InterruptedException e) {
            run.workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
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

    private static long deadlineAfter(long delayMs) {
        long now = System.currentTimeMillis();
        return now + Math.min(Math.max(0L, delayMs), Long.MAX_VALUE - now);
    }

    private static Result outcome(DomainOutcome outcome, Integer status) {
        return new Result(outcome, status, List.of(), Set.of(), 0L, null);
    }

    private final class CrawlRun {

        final String id;
        final Settings settings;
        final HostFrontier frontier = new HostFrontier();
        final ExecutorService workers;
        final Thread supervisor;

        private final AtomicBoolean stopRequested = new AtomicBoolean();
        private final AtomicBoolean failed = new AtomicBoolean();

        CrawlRun(String id, Settings settings) {
            this.id = id;
            this.settings = settings;
            workers = Executors.newFixedThreadPool(settings.threads());
            supervisor = new Thread(this::supervise, "crawl-supervisor-" + id);
        }

        void begin() {
            for (int i = 0; i < settings.threads(); i++) {
                workers.submit(this::workerLoop);
            }
            workers.shutdown();
            supervisor.start();
        }

        void requestStop() {
            if (stopRequested.compareAndSet(false, true)) {
                frontier.finishTaking();
                sessions.stopping(id);
            }
        }

        private void supervise() {
            boolean interrupted = false;
            try {
                long durationMinutes = config.getMaxDurationMinutes();
                if (!workers.awaitTermination(durationMinutes, TimeUnit.MINUTES)) {
                    log.warn("Crawl session {} reached the {} minute limit", id, durationMinutes);
                    stopRequested.set(true);
                    frontier.finishTaking();
                    workers.shutdownNow();
                }
            } catch (InterruptedException e) {
                interrupted = true;
                stopRequested.set(true);
                workers.shutdownNow();
            }
            while (!workers.isTerminated()) {
                try {
                    if (!workers.awaitTermination(FORCE_STOP_GRACE_SECONDS, TimeUnit.SECONDS)) {
                        log.warn("Waiting for crawl session {} workers to finish", id);
                    }
                } catch (InterruptedException e) {
                    interrupted = true;
                    stopRequested.set(true);
                    workers.shutdownNow();
                }
            }
            pageRank.refresh();
            synchronized (lifecycleLock) {
                CrawlState state = failed.get() ? CrawlState.FAILED
                        : stopRequested.get() ? CrawlState.STOPPED : CrawlState.COMPLETED;
                try {
                    sessions.finish(id, state);
                    log.info("Crawl session {} finished in state {}", id, state);
                } catch (RuntimeException e) {
                    log.error("Could not finalize crawl session {}; restart to recover its checkpoint", id, e);
                    return;
                }
                activeRun = null;
                indexing.crawlFinished(state);
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private void workerLoop() {
            while (!stopRequested.get() && !failed.get() && !Thread.currentThread().isInterrupted()) {
                Task task;
                try {
                    task = frontier.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (task == null) {
                    return;
                }
                try {
                    Result result = process(task);
                    if (result != null) {
                        settle(task, result);
                    }
                } catch (RuntimeException e) {
                    failed.set(true);
                    frontier.finishTaking();
                    log.error("Crawl session {} could not checkpoint {}", id, task.url(), e);
                } finally {
                    frontier.complete(task);
                }
            }
        }

        private Result process(Task task) {
            if (stopRequested.get() || failed.get()) {
                return null;
            }
            if (!canFetchHost(task.host())) {
                log.debug("Skipping {} because its host is outside the selected scope or unsuitable", task.url());
                return outcome(null, null);
            }
            long robotsDelay = 0L;
            if (settings.respectRobotsTxt()) {
                Decision decision = robotsTxtService.check(task.url(), this::canFetchHost,
                        settings.userAgent(), settings.timeoutMs(), settings.domainSuffix());
                if (!decision.allowed()) {
                    return Thread.currentThread().isInterrupted() ? null
                            : outcome(decision.outcome(), decision.httpStatus());
                }
                robotsDelay = decision.crawlDelayMs();
            }
            if (stopRequested.get() || failed.get() || Thread.currentThread().isInterrupted()) {
                return null;
            }

            long readyAt = deadlineAfter(Math.max(settings.delayMs(), robotsDelay));
            long remaining = sessions.reserveFetch(id, task, readyAt);
            if (remaining < 0) {
                return null;
            }
            frontier.restoreCooldown(task.host(), readyAt);
            if (remaining == 0) {
                frontier.finishTaking();
            }
            try {
                Connection.Response response = Jsoup.connect(task.url())
                        .userAgent(settings.userAgent())
                        .timeout(settings.timeoutMs())
                        .ignoreHttpErrors(true)
                        .ignoreContentType(true)
                        .followRedirects(false)
                        .maxBodySize(MAX_BODY_SIZE_BYTES)
                        .execute();
                return handleResponse(task, response);
            } catch (IOException | IllegalArgumentException e) {
                log.debug("Fetch failed for {}: {}", task.url(), e.getMessage());
                return Thread.currentThread().isInterrupted() ? null : outcome(DomainOutcome.NETWORK_ERROR, null);
            }
        }

        private boolean canFetchHost(String host) {
            return settings.policy().allows(host) && !inventory.isUnsuitable(id, host);
        }

        private Result handleResponse(Task task, Connection.Response response) throws IOException {
            int status = response.statusCode();
            if (REDIRECT_STATUSES.contains(status)) {
                response.bodyStream().close();
                return redirect(task, status, response.header("Location"));
            }
            String retryAfter = response.header("Retry-After");
            if (status == 429 || (status == 503 && retryAfter != null)) {
                response.bodyStream().close();
                return new Result(DomainOutcome.RATE_LIMITED, status, List.of(), Set.of(),
                        deadlineAfter(retryDelayMs(retryAfter)), null);
            }
            if (status < 200 || status >= 300 || status == 206) {
                response.bodyStream().close();
                return outcome(DomainOutcome.HTTP_ERROR, status);
            }
            String contentType = response.contentType();
            String mediaType = contentType == null ? "" : contentType.split(";", 2)[0].trim();
            if (!mediaType.equalsIgnoreCase("text/html") && !mediaType.equalsIgnoreCase("application/xhtml+xml")) {
                response.bodyStream().close();
                return outcome(DomainOutcome.NON_HTML, status);
            }

            String rawHtml = response.readBody();
            if (response.isTruncated()) {
                return outcome(DomainOutcome.TRUNCATED, status);
            }
            Document doc = response.parse();
            Set<String> hosts = new LinkedHashSet<>();
            Set<String> outgoing = new LinkedHashSet<>();
            List<Task> links = collectLinks(doc, task.depth(), hosts, outgoing);
            RawCrawledPage page = RawCrawledPage.builder()
                    .url(task.url())
                    .subdomain(task.host())
                    .rawHtml(rawHtml)
                    .outgoingLinks(outgoing)
                    .httpStatus(status)
                    .crawledAt(Instant.now())
                    .build();
            return new Result(DomainOutcome.HTML_UNASSESSED, status, links, hosts, 0L, page);
        }

        private DomainOutcome publish(RawCrawledPage page) {
            DocumentService handler = documentService.getIfAvailable();
            if (handler == null) {
                return DomainOutcome.HTML_UNASSESSED;
            }
            if (handler.saveOrUpdateFromCrawl(page) == null) return DomainOutcome.LOW_VALUE_HTML;
            pageRank.replaceLinks(page.getUrl(), page.getOutgoingLinks());
            return DomainOutcome.USEFUL_HTML;
        }

        private Result redirect(Task task, int status, String location) {
            Optional<String> target = normalize(location, task.url());
            if (target.isEmpty()) {
                return outcome(DomainOutcome.REDIRECT_REJECTED, status);
            }
            Task next = new Task(target.get(), task.depth(), task.redirects() + 1);
            List<Task> allowed = task.redirects() < MAX_REDIRECTS && settings.policy().allows(next.host())
                    ? List.of(next) : List.of();
            DomainOutcome result = allowed.isEmpty() ? DomainOutcome.REDIRECT_REJECTED : DomainOutcome.REDIRECT;
            return new Result(result, status, allowed, Set.of(next.host()), 0L, null);
        }

        private List<Task> collectLinks(Document doc, int depth, Set<String> hosts, Set<String> outgoing) {
            Set<Task> links = new LinkedHashSet<>();
            for (Element link : doc.select("a[href]")) {
                normalize(link.absUrl("href"), null).ifPresent(url -> {
                    Task next = new Task(url, depth + 1, 0);
                    hosts.add(next.host());
                    // Include links to known pages even at the crawl depth limit.
                    if (countsForRank(link, url, doc.location())) {
                        outgoing.add(url);
                    }
                    if (depth < settings.maxDepth() && settings.policy().allows(next.host())) {
                        links.add(next);
                    }
                });
            }
            return List.copyOf(links);
        }

        private Optional<String> normalize(String url, String base) {
            return urlFilter.normalizeAndFilter(url, base, settings.domainSuffix());
        }

        private void settle(Task task, Result result) {
            // Keep enqueue order the same as the committed discovery order.
            synchronized (frontier) {
                List<Task> queued;
                try {
                    queued = sessions.settle(id, task, result, settings.policy(), this::publish);
                } catch (RuntimeException e) {
                    if (result.page() != null) {
                        try {
                            sessions.recordPersistenceFailure(id);
                        } catch (RuntimeException countFailure) {
                            e.addSuppressed(countFailure);
                        }
                    }
                    throw e;
                }
                if (result.retryAt() > 0) {
                    frontier.restoreCooldown(task.host(), result.retryAt());
                }
                for (Task next : queued) {
                    if (next.retriedAfterBackoff()) {
                        frontier.offerRetry(next);
                    } else {
                        frontier.offer(next);
                    }
                }
            }
        }
    }
}
