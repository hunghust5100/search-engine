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
import com.matrix.search.crawler.robots.RetryAfter;
import com.matrix.search.crawler.robots.RobotsTxtService;
import com.matrix.search.crawler.robots.RobotsTxtService.Decision;
import com.matrix.search.crawler.robots.RobotsTxtService.RequestGate;
import com.matrix.search.crawler.service.CrawlSessionStore.Result;
import com.matrix.search.crawler.service.CrawlSessionStore.Session;
import com.matrix.search.crawler.service.CrawlSessionStore.Settings;
import com.matrix.search.crawler.service.CrawlSessionStore.Settled;
import com.matrix.search.crawler.service.HostFrontier.Task;
import com.matrix.search.document.service.DocumentService;
import com.matrix.search.indexer.service.IndexingCoordinator;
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
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Runs one crawl session at a time using a durable queue and a per-host scheduler. */
@Service
@RequiredArgsConstructor
@Slf4j
public class CrawlerServiceImpl implements CrawlerService {

    private static final long FORCE_STOP_GRACE_SECONDS = 30;
    private static final long DIAGNOSTIC_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_BODY_SIZE_BYTES = 5 * 1024 * 1024;
    private static final int MAX_THREADS = 64;
    private static final int MAX_REDIRECTS = 10;
    private static final int MAX_SEEDS = 128;
    static final int MAX_CHILD_URLS = 8192;
    static final int MAX_LINK_BYTES = 2 * 1024 * 1024;
    private static final int RANKING_LINK_BSON_BUDGET = 4 * 1024 * 1024;
    private static final int BSON_STRING_ELEMENT_OVERHEAD = 17;
    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);
    private static final long DEFAULT_BACKOFF_MS = TimeUnit.MINUTES.toMillis(1);
    private static final int ROBOTS_FAILURES_PER_SEGMENT = 3;

    static boolean countsForRank(Element link, String target, String source) {
        return !target.equals(source)
                && link.closest("nav, header, footer, aside, [role=navigation]") == null
                && !link.is("[rel~=\\b(?i:nofollow)\\b]");
    }

    record ExtractedLinks(List<Task> queued, Set<String> hosts, Set<String> outgoing,
                          boolean discoveryLimited, boolean rankingLimited) { }

    static ExtractedLinks collectLinks(Document doc, int depth, Function<String, Optional<String>> normalize,
                                       Predicate<String> hostAllowed) {
        Set<Task> queued = new LinkedHashSet<>();
        Set<String> hosts = new LinkedHashSet<>();
        Set<String> outgoing = new LinkedHashSet<>();
        int outgoingBytesLeft = RANKING_LINK_BSON_BUDGET - 5;
        int frontierBytesLeft = MAX_LINK_BYTES;
        boolean discoveryLimited = false;
        boolean rankingLimited = false;
        int childDepth = depth < Integer.MAX_VALUE ? depth + 1 : depth;
        for (Element link : doc.select("a[href]")) {
            Optional<String> normalized = normalize.apply(link.absUrl("href"));
            if (normalized.isEmpty()) {
                continue;
            }
            String url = normalized.get();
            Task next = new Task(url, childDepth, 0);
            if (hosts.size() < MAX_CHILD_URLS) {
                hosts.add(next.host());
            }
            // Canonical URLs are ASCII. Frontier cost also includes the host and document fields.
            int queueBytes = url.length() + next.host().length() + 128;
            if (hostAllowed.test(next.host()) && !queued.contains(next)) {
                if (queued.size() < MAX_CHILD_URLS && queueBytes <= frontierBytesLeft) {
                    queued.add(next);
                    frontierBytesLeft -= queueBytes;
                } else {
                    discoveryLimited = true;
                }
            }
            int linkBytes = url.length() + BSON_STRING_ELEMENT_OVERHEAD;
            if (countsForRank(link, url, doc.location()) && !outgoing.contains(url)) {
                if (linkBytes <= outgoingBytesLeft) {
                    outgoing.add(url);
                    outgoingBytesLeft -= linkBytes;
                } else {
                    rankingLimited = true;
                }
            }
        }
        return new ExtractedLinks(List.copyOf(queued), hosts, outgoing, discoveryLimited, rankingLimited);
    }

    private final CrawlerConfig config;
    private final UrlFilter urlFilter;
    private final RobotsTxtService robotsTxtService;
    private final ObjectProvider<DocumentService> documentService;
    private final CrawlSessionStore sessions;
    private final DomainInventory inventory;
    private final IndexingCoordinator indexing;

    private final Object lifecycleLock = new Object();
    private volatile CrawlRun activeRun;
    private volatile boolean shuttingDown;
    private Terminal pendingTerminal;

    private record Terminal(String id, CrawlState state) { }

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
        if (requested.size() > MAX_SEEDS) {
            throw new IllegalArgumentException("A crawl can use at most " + MAX_SEEDS + " seed URLs.");
        }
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
        if (shuttingDown || activeRun != null) {
            throw new IllegalStateException("A crawl cannot be started while another run is active or the app is shutting down.");
        }
        reconcileTerminal();
        if (indexing.isExportPending()) {
            throw new IllegalStateException("The previous crawl is finishing its index and snapshots.");
        }
    }

    private CrawlStatusResponse launch(CrawlRun run, boolean resume) {
        try {
            run.unsuitableHosts.addAll(inventory.unsuitableHosts(run.id));
            if (resume) {
                sessions.resume(run.id);
            }
            CrawlStatusResponse accepted = statusSnapshot(sessions.latest());
            robotsTxtService.clearCache();
            activeRun = run;
            if (shuttingDown) {
                run.requestStop();
            }
            run.begin();
            log.info("Crawl session {} began with seeds={}, maxPages={}, maxDepth={}, threads={}",
                    run.id, run.settings.seeds(), run.settings.maxPages(), run.settings.maxDepth(), run.settings.threads());
            return accepted;
        } catch (RuntimeException | Error failure) {
            if (run.supervisor.getState() == Thread.State.NEW) {
                run.workers.shutdownNow();
                activeRun = null;
                pendingTerminal = new Terminal(run.id, CrawlState.STOPPED);
            }
            throw failure;
        }
    }

    private void reconcileTerminal() {
        reconcileTerminal(pendingTerminal == null ? sessions.latest() : null);
    }

    private void reconcileTerminal(Session last) {
        Terminal pending = pendingTerminal;
        if (pending == null && isUnfinished(last)) {
            pending = new Terminal(last.id(), CrawlState.STOPPED);
        }
        if (pending != null) {
            persistTerminal(pending);
            pendingTerminal = null;
        }
    }

    private static boolean isUnfinished(Session run) {
        return run != null && (run.status().getState() == CrawlState.RUNNING
                || run.status().getState() == CrawlState.STOPPING);
    }

    private void persistTerminal(Terminal terminal) {
        CrawlState actual = sessions.finish(terminal.id(), terminal.state());
        log.info("Crawl session {} finished in state {}", terminal.id(), actual);
        indexing.crawlFinished(terminal.id(), actual);
    }

    @Override
    public CrawlStatusResponse stop() {
        synchronized (lifecycleLock) {
            if (activeRun == null || !activeRun.requestStop()) {
                throw new IllegalStateException("No crawl is accepting stop requests.");
            }
            sessions.stopping(activeRun.id);
        }
        return status();
    }

    @Override
    public CrawlStatusResponse status() {
        synchronized (lifecycleLock) {
            if (activeRun == null) {
                Session last = sessions.latest();
                if (pendingTerminal != null || isUnfinished(last)) {
                    reconcileTerminal(last);
                    last = sessions.latest();
                }
                return statusSnapshot(last);
            }
        }
        return statusSnapshot(sessions.latest());
    }

    private CrawlStatusResponse statusSnapshot(Session last) {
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
        var indexingStatus = indexing.status();
        status.setIndexerState(indexingStatus.state().name());
        status.setUnindexedDocuments(indexingStatus.unindexedDocuments());
        status.setExportRunId(indexingStatus.exportRunId());
        status.setSnapshotReady(indexing.isSnapshotPublished(status.getRunId()));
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
        shuttingDown = true;
        CrawlRun run = activeRun;
        if (run == null) {
            return;
        }
        run.requestStop();
        try {
            run.supervisor.join(TimeUnit.SECONDS.toMillis(FORCE_STOP_GRACE_SECONDS));
            if (run.supervisor.isAlive()) {
                run.workers.shutdownNow();
                run.supervisor.interrupt();
                run.supervisor.join(TimeUnit.SECONDS.toMillis(5));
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

    private static long deadlineAfter(long delayMs) {
        return deadlineFrom(System.currentTimeMillis(), delayMs);
    }

    private static long deadlineFrom(long now, long delayMs) {
        return now + Math.min(Math.max(0L, delayMs), Long.MAX_VALUE - now);
    }

    private static Result outcome(DomainOutcome outcome, Integer status) {
        return new Result(outcome, status, List.of(), Set.of(), 0L, null);
    }

    private record Processed(Result result, HostPacing.Checkpoint pacing) { }

    private final class CrawlRun {

        final String id;
        final Settings settings;
        final HostFrontier frontier = new HostFrontier();
        final ExecutorService workers;
        final Thread supervisor;

        private final Object settlementOrder = new Object();
        private final Set<String> unsuitableHosts = ConcurrentHashMap.newKeySet();
        private final Map<String, Boolean> loadedHostState = new ConcurrentHashMap<>();
        private final Map<String, Integer> robotsFailures = new ConcurrentHashMap<>();
        private final CrawlMetrics metrics = new CrawlMetrics();
        private final AtomicBoolean stopRequested = new AtomicBoolean();
        private final AtomicBoolean budgetClaimed = new AtomicBoolean();
        private final AtomicBoolean robotsSuspended = new AtomicBoolean();
        private final AtomicBoolean failed = new AtomicBoolean();
        private final CountDownLatch workerSubmission = new CountDownLatch(1);
        private volatile boolean finalizing;
        private long startedAtNanos;
        private long reportedWorkerWaitNanos;
        private long reportedCooldownWaitNanos;

        CrawlRun(String id, Settings settings) {
            this.id = id;
            this.settings = settings;
            workers = Executors.newFixedThreadPool(settings.threads(),
                    Thread.ofPlatform().daemon().name("crawl-worker-", 1).factory());
            supervisor = Thread.ofPlatform().daemon().name("crawl-supervisor-" + id).unstarted(this::supervise);
        }

        void begin() {
            startedAtNanos = System.nanoTime();
            metrics.start(startedAtNanos);
            supervisor.start();
            try {
                for (int i = 0; i < settings.threads(); i++) {
                    workers.execute(this::workerLoop);
                }
            } catch (RuntimeException | Error e) {
                failed.set(true);
                frontier.finishTaking();
                workers.shutdownNow();
                throw e;
            } finally {
                workers.shutdown();
                workerSubmission.countDown();
            }
        }

        boolean requestStop() {
            if (finalizing || budgetClaimed.get() || frontier.drained() || !stopRequested.compareAndSet(false, true)) {
                return false;
            }
            frontier.finishTaking();
            return true;
        }

        private void supervise() {
            boolean interrupted = false;
            try {
                workerSubmission.await();
                long durationMinutes = config.getMaxDurationMinutes();
                long maxDuration = TimeUnit.MINUTES.toNanos(durationMinutes);
                while (!workers.isTerminated()) {
                    long remaining = maxDuration - (System.nanoTime() - startedAtNanos);
                    if (remaining <= 0) {
                        log.warn("Crawl session {} reached the {} minute limit", id, durationMinutes);
                        stopRequested.set(true);
                        frontier.finishTaking();
                        workers.shutdownNow();
                        break;
                    }
                    if (!workers.awaitTermination(Math.min(remaining, DIAGNOSTIC_INTERVAL_NANOS),
                            TimeUnit.NANOSECONDS) && remaining > DIAGNOSTIC_INTERVAL_NANOS) {
                        reportDiagnostics("periodic");
                    }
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
                        reportDiagnostics("stopping");
                    }
                } catch (InterruptedException e) {
                    interrupted = true;
                    stopRequested.set(true);
                    workers.shutdownNow();
                }
            }
            Terminal terminal;
            synchronized (lifecycleLock) {
                finalizing = true;
                CrawlState state = failed.get() ? CrawlState.FAILED
                        : !budgetClaimed.get() && (stopRequested.get() || robotsSuspended.get())
                              ? CrawlState.STOPPED : CrawlState.COMPLETED;
                terminal = new Terminal(id, state);
            }
            boolean persisted = false;
            try {
                reportDiagnostics("final");
                for (int attempt = 0; attempt < 3; attempt++) {
                    try {
                        persistTerminal(terminal);
                        persisted = true;
                        break;
                    } catch (RuntimeException e) {
                        if (attempt == 2 || Thread.currentThread().isInterrupted()) {
                            log.warn("Crawl session {} needs terminal-state reconciliation after MongoDB recovers", id, e);
                            break;
                        }
                        TimeUnit.MILLISECONDS.sleep(100L << attempt);
                    }
                }
            } catch (InterruptedException e) {
                interrupted = true;
            } finally {
                synchronized (lifecycleLock) {
                    if (!persisted) {
                        pendingTerminal = terminal;
                    }
                    activeRun = null;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private void reportDiagnostics(String phase) {
            HostFrontier.Activity activity = frontier.activity();
            CrawlMetrics.Interval sample = metrics.report(System.nanoTime());
            long workerWaitMs = TimeUnit.NANOSECONDS.toMillis(activity.workerWaitNanos() - reportedWorkerWaitNanos);
            long cooldownWaitMs = TimeUnit.NANOSECONDS.toMillis(activity.cooldownWaitNanos() - reportedCooldownWaitNanos);
            reportedWorkerWaitNanos = activity.workerWaitNanos();
            reportedCooldownWaitNanos = activity.cooldownWaitNanos();
            log.info("Crawl diagnostics runId={} phase={} intervalSeconds={} attempts={} attemptsPerSecond={} "
                            + "settled={} settlementsPerSecond={} queuedUrls={} readyHosts={} activeHosts={} "
                            + "coolingHosts={} longestCooldownMs={} waitingWorkers={} cooldownWaiters={} "
                            + "workerWaitMs={} cooldownWaitMs={} reserveMeanMs={} reserveMaxMs={} "
                            + "settleMeanMs={} settleMaxMs={} settleQueueMeanMs={} hostResponses={} otherResponses={} "
                            + "discoveryLimitedPages={}",
                    id, phase, decimal(sample.seconds()), sample.totalAttempts(), decimal(sample.attemptsPerSecond()),
                    sample.totalSettlements(), decimal(sample.settlementsPerSecond()), activity.queuedUrls(),
                    activity.readyHosts(), activity.activeHosts(), activity.coolingHosts(), activity.longestCooldownMs(),
                    activity.waitingWorkers(), activity.cooldownWaiters(), workerWaitMs, cooldownWaitMs,
                    decimal(sample.reserveMeanMs()), decimal(sample.reserveMaxMs()), decimal(sample.settleMeanMs()),
                    decimal(sample.settleMaxMs()), decimal(sample.settleQueueMeanMs()), sample.hostResponses(),
                    sample.otherResponses(), sample.discoveryLimitedPages());
        }

        private static String decimal(double value) {
            return String.format(Locale.ROOT, "%.2f", value);
        }

        private void workerLoop() {
            try {
                work();
            } catch (RuntimeException | Error e) {
                failed.set(true);
                frontier.finishTaking();
                log.error("Crawl session {} lost a worker", id, e);
            }
        }

        private void work() {
            while (!stopRequested.get() && !failed.get() && !Thread.currentThread().isInterrupted()) {
                Task task;
                try {
                    task = frontier.take(this::refill);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (task == null) {
                    return;
                }
                try {
                    Task current = sessions.currentTask(id, task);
                    Processed result = current == null ? null : process(current);
                    if (result != null) {
                        settle(current, result);
                    }
                } finally {
                    frontier.complete(task);
                }
            }
        }

        private List<Task> refill(Set<String> resident, Set<String> excludedHosts, int limit) {
            List<Task> batch = sessions.refill(id, resident, excludedHosts, limit);
            batch.forEach(task -> ensureHostState(task.host()));
            return batch;
        }

        private void ensureHostState(String host) {
            loadedHostState.computeIfAbsent(host, key -> {
                HostPacing.Checkpoint state = sessions.readHostState(id, key);
                frontier.restorePacing(key, state.readyAt(), state.pacing());
                return Boolean.TRUE;
            });
        }

        private Processed process(Task task) {
            if (!mayDispatch()) {
                return null;
            }
            if (!canFetchHost(task.host())) {
                log.debug("Skipping {} because its host is outside the selected scope or unsuitable", task.url());
                return new Processed(outcome(null, null), null);
            }
            long robotsDelay = 0L;
            if (settings.respectRobotsTxt()) {
                Decision decision = robotsTxtService.check(task.url(), this::canFetchHost,
                        settings.userAgent(), settings.timeoutMs(), settings.domainSuffix(), robotsGate(task.host()));
                if (!decision.allowed()) {
                    if (!mayDispatch()) {
                        return null;
                    }
                    if (decision.retryAt() > 0) {
                        int failures = 0;
                        if (decision.outcome() != null) {
                            sessions.recordRobotsDeferral(id, task.host(), decision.outcome(), decision.httpStatus(),
                                    settings.policy());
                            failures = robotsFailures.merge(task.host(), 1, Integer::sum);
                        }
                        if (failures >= ROBOTS_FAILURES_PER_SEGMENT) {
                            robotsSuspended.set(true);
                            frontier.suspend(task);
                            log.warn("Crawl session {} deferred host {} to a later resume after {} robots failures",
                                    id, task.host(), ROBOTS_FAILURES_PER_SEGMENT);
                        } else {
                            frontier.defer(task, decision.retryAt());
                        }
                        return null;
                    }
                    return new Processed(outcome(decision.outcome(), decision.httpStatus()), null);
                }
                robotsFailures.remove(task.host());
                robotsDelay = decision.crawlDelayMs();
            }
            if (!mayDispatch()) {
                return null;
            }

            frontier.learnCrawlDelay(task.host(), robotsDelay);
            long waitUntil = frontier.acquireNetwork(task.host());
            if (waitUntil > 0) {
                frontier.defer(task, waitUntil);
                return null;
            }
            return fetchPage(task, frontier.robotsDelay(task.host()));
        }

        private boolean mayDispatch() {
            return !stopRequested.get() && !budgetClaimed.get() && !failed.get()
                    && !Thread.currentThread().isInterrupted();
        }

        private RequestGate robotsGate(String originalHost) {
            return new RequestGate() {
                @Override
                public long acquire(String host) {
                    if (!mayDispatch()) {
                        return deadlineAfter(50);
                    }
                    ensureHostState(host);
                    long wait = frontier.acquireNetwork(host);
                    if (wait == 0) {
                        try {
                            long spacing = frontier.pacing(host).delayMs(Math.max(settings.delayMs(),
                                    frontier.robotsDelay(host)));
                            sessions.saveHostCooldown(id, host, deadlineAfter(spacing), null);
                            if (!mayDispatch()) {
                                frontier.releaseNetwork(host, 0L, 0L);
                                return deadlineAfter(50);
                            }
                        } catch (RuntimeException | Error e) {
                            frontier.releaseNetwork(host, 0L, 0L);
                            throw e;
                        }
                    }
                    return wait;
                }

                @Override
                public void release(String host, long startedAt, long retryAt, long crawlDelayMs, Integer status) {
                    long floor = Math.max(settings.delayMs(), Math.max(crawlDelayMs, frontier.robotsDelay(host)));
                    long readyAt = Math.max(retryAt, deadlineFrom(startedAt, frontier.pacing(host).delayMs(floor)));
                    try {
                        metrics.response(host, status, true);
                        if (readyAt > System.currentTimeMillis()) {
                            sessions.saveHostCooldown(id, host, readyAt, null);
                        }
                        if (retryAt > 0 && !host.equals(originalHost)) {
                            sessions.saveHostCooldown(id, originalHost, retryAt, null);
                        }
                    } finally {
                        frontier.releaseNetwork(host, startedAt, readyAt);
                        frontier.learnCrawlDelay(host, crawlDelayMs);
                    }
                }
            };
        }

        private Processed fetchPage(Task task, long robotsDelay) {
            long minimumDelay = Math.max(settings.delayMs(), robotsDelay);
            HostPacing pacing = frontier.pacing(task.host());
            long effectiveDelay = pacing.delayMs(minimumDelay);
            long requestStartedAt = 0L;
            long readyAt = 0L;
            try {
                long reservationStarted = System.nanoTime();
                long remaining;
                try {
                    long reserveReadyAt = effectiveDelay == 0 ? 0L : deadlineAfter(effectiveDelay);
                    remaining = sessions.reserveFetch(id, task, reserveReadyAt);
                } finally {
                    metrics.reserved(System.nanoTime() - reservationStarted);
                }
                if (remaining < 0) {
                    return null;
                }
                if (remaining == 0) {
                    budgetClaimed.set(true);
                    frontier.finishTaking();
                }
                if (stopRequested.get() || failed.get() || Thread.currentThread().isInterrupted()) {
                    return null;
                }
                requestStartedAt = System.currentTimeMillis();
                readyAt = deadlineFrom(requestStartedAt, effectiveDelay);
                Result result = fetchResponse(task);
                metrics.response(task.host(), result.httpStatus(), false);
                if (Thread.currentThread().isInterrupted()) {
                    return null;
                }
                boolean rateLimited = result.outcome() == DomainOutcome.RATE_LIMITED;
                HostPacing next = pacing.afterResponse(result.httpStatus(), rateLimited,
                        result.outcome() == DomainOutcome.REDIRECT);
                if (rateLimited) {
                    long responseAt = System.currentTimeMillis();
                    long newDelay = next.delayMs(minimumDelay);
                    readyAt = Math.max(readyAt, Math.max(result.retryAt(), deadlineFrom(responseAt, newDelay)));
                    sessions.saveHostCooldown(id, task.host(), readyAt, next);
                    if (next.penaltyLevel() != pacing.penaltyLevel()) {
                        log.info("Crawl host throttled runId={} host={} status={} penaltyLevel={} spacingMs={} cooldownMs={}",
                                id, task.host(), result.httpStatus(), next.penaltyLevel(), newDelay, readyAt - responseAt);
                    }
                } else if (result.outcome() == DomainOutcome.REDIRECT && result.retryAt() > System.currentTimeMillis()) {
                    String target = result.discovered().getFirst().host();
                    ensureHostState(target);
                    sessions.saveHostCooldown(id, target, result.retryAt(), null);
                    frontier.restoreCooldown(target, result.retryAt());
                }
                return new Processed(result, new HostPacing.Checkpoint(readyAt, next));
            } finally {
                frontier.releaseNetwork(task.host(), requestStartedAt, readyAt);
            }
        }

        private Result fetchResponse(Task task) {
            try {
                Connection request = Jsoup.connect(task.url())
                        .userAgent(settings.userAgent())
                        .timeout(settings.timeoutMs())
                        .ignoreHttpErrors(true)
                        .ignoreContentType(true)
                        .followRedirects(false)
                        .maxBodySize(MAX_BODY_SIZE_BYTES);
                metrics.fetching();
                return handleResponse(task, request.execute());
            } catch (IOException | IllegalArgumentException e) {
                log.debug("Fetch failed for {}: {}", task.url(), e.getMessage());
                return outcome(DomainOutcome.NETWORK_ERROR, null);
            }
        }

        private boolean canFetchHost(String host) {
            return settings.policy().allows(host) && !unsuitableHosts.contains(host);
        }

        private Result handleResponse(Task task, Connection.Response response) throws IOException {
            int status = response.statusCode();
            if (REDIRECT_STATUSES.contains(status)) {
                response.bodyStream().close();
                return redirect(task, status, response.header("Location"), response.header("Retry-After"));
            }
            String retryAfter = response.header("Retry-After");
            if (status == 429 || (status == 503 && retryAfter != null)) {
                response.bodyStream().close();
                return new Result(DomainOutcome.RATE_LIMITED, status, List.of(), Set.of(),
                        RetryAfter.deadline(retryAfter, System.currentTimeMillis(), DEFAULT_BACKOFF_MS), null);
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
            ExtractedLinks links = collectLinks(doc, task.depth(), url -> normalize(url, null), settings.policy()::allows);
            if (links.discoveryLimited()) {
                metrics.discoveryLimited();
            }
            if (links.rankingLimited()) {
                log.warn("PageRank outgoing links reached the BSON budget of {} bytes for {}", RANKING_LINK_BSON_BUDGET,
                        task.url());
            }
            RawCrawledPage page = RawCrawledPage.builder()
                    .url(task.url())
                    .subdomain(task.host())
                    .rawHtml(rawHtml)
                    .outgoingLinks(links.outgoing())
                    .httpStatus(status)
                    .crawledAt(Instant.now())
                    .build();
            return new Result(DomainOutcome.HTML_UNASSESSED, status, links.queued(), links.hosts(), 0L, page);
        }

        private Supplier<DomainOutcome> preparePublication(RawCrawledPage page) {
            DocumentService handler = documentService.getIfAvailable();
            if (handler == null) {
                return () -> DomainOutcome.HTML_UNASSESSED;
            }
            var prepared = handler.prepareFromCrawl(page);
            return () -> prepared.get() == null
                    ? DomainOutcome.LOW_VALUE_HTML : DomainOutcome.USEFUL_HTML;
        }

        private Result redirect(Task task, int status, String location, String retryAfter) {
            Optional<String> target = normalize(location, task.url());
            if (target.isEmpty()) {
                return outcome(DomainOutcome.REDIRECT_REJECTED, status);
            }
            Task next = new Task(target.get(), task.depth(), task.redirects() + 1);
            List<Task> allowed = task.redirects() < MAX_REDIRECTS && settings.policy().allows(next.host())
                    ? List.of(next) : List.of();
            DomainOutcome result = allowed.isEmpty() ? DomainOutcome.REDIRECT_REJECTED : DomainOutcome.REDIRECT;
            long retryAt = RetryAfter.deadline(retryAfter, System.currentTimeMillis(), 0L);
            return new Result(result, status, allowed, Set.of(next.host()), retryAt, null);
        }

        private Optional<String> normalize(String url, String base) {
            return urlFilter.normalizeAndFilter(url, base, settings.domainSuffix());
        }

        private void settle(Task task, Processed processed) {
            Result result = processed.result();
            Supplier<DomainOutcome> publish = null;
            if (result.page() != null) {
                try {
                    publish = preparePublication(result.page());
                } catch (RuntimeException e) {
                    recordPersistenceFailure(result, e);
                    throw e;
                }
            }

            // Only the commit-to-enqueue order is serialized. The scheduler can take tasks during Mongo writes.
            long queuedAt = System.nanoTime();
            synchronized (settlementOrder) {
                HostPacing.Checkpoint pacing = processed.pacing();
                if (pacing != null && pacing.readyAt() <= System.currentTimeMillis()
                        && pacing.pacing().equals(frontier.pacing(task.host()))) {
                    pacing = null;
                }
                Settled settled = checkpoint(task, result, publish, pacing, queuedAt);
                if (settled.unsuitable()) {
                    unsuitableHosts.add(task.host());
                }
                if (pacing != null) {
                    frontier.restorePacing(task.host(), pacing.readyAt(), pacing.pacing());
                }
                if (settled.queued().stream().anyMatch(next -> next.retriedAfterBackoff()
                        && next.url().equals(task.url()))) {
                    frontier.retryAfterSettlement(task);
                }
                if (!settled.queued().isEmpty()) {
                    frontier.discovered();
                }
            }
        }

        private Settled checkpoint(Task task, Result result, Supplier<DomainOutcome> publish,
                                   HostPacing.Checkpoint pacing, long queuedAt) {
            long started = System.nanoTime();
            boolean committed = false;
            try {
                Settled settled = sessions.settle(id, task, result, settings.policy(), publish, pacing,
                        settings.maxDepth());
                committed = true;
                return settled;
            } catch (RuntimeException e) {
                recordPersistenceFailure(result, e);
                throw e;
            } finally {
                metrics.settled(System.nanoTime() - started, started - queuedAt, committed);
            }
        }

        private void recordPersistenceFailure(Result result, RuntimeException failure) {
            if (result.page() != null) {
                try {
                    sessions.recordPersistenceFailure(id);
                } catch (RuntimeException countFailure) {
                    failure.addSuppressed(countFailure);
                }
            }
        }
    }
}
