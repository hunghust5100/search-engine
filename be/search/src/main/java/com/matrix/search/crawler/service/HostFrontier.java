package com.matrix.search.crawler.service;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * FIFO within a host, round-robin across eligible hosts. Workers only claim a host
 * when it has no in-flight task and its next fetch time has arrived.
 */
final class HostFrontier {

    private static final long CLOCK_CHECK_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final long MAX_MONOTONIC_COOLDOWN_MS = TimeUnit.DAYS.toMillis(365);
    static final int WINDOW_SIZE = 1024;
    private static final int REFILL_SIZE = 128;

    @FunctionalInterface
    interface Loader {
        List<Task> load(Set<String> resident, Set<String> excludedHosts, int limit);
    }

    record Task(String url, String host, int depth, int redirects, boolean retriedAfterBackoff) {
        Task(String url, int depth, int redirects) {
            this(url, URI.create(url).getHost(), depth, redirects, false);
        }
    }

    record Activity(int queuedUrls, int readyHosts, int activeHosts, int coolingHosts, long longestCooldownMs,
                    int waitingWorkers, int cooldownWaiters, long workerWaitNanos, long cooldownWaitNanos) { }

    private static final class HostQueue {
        private final ArrayDeque<Task> tasks = new ArrayDeque<>();
        private Task inFlight;
        private Task requeueHead;
        private boolean networkInUse;
        private boolean parked;
        private boolean suspended;
        private long nextFetchAtNanos = System.nanoTime();
        private long readyAtMillis;
        private long lastRequestStartedAt;
        private long crawlDelayMs;
        private HostPacing pacing = HostPacing.NORMAL;
    }

    private final Map<String, HostQueue> hosts = new HashMap<>();
    private final Map<String, HostQueue> pendingHosts = new LinkedHashMap<>();
    private int queued;
    private int inFlight;
    private boolean takingFinished;
    private boolean drained;
    private boolean loading;
    private Set<String> lastEmptyHosts;
    private long discoveryVersion;
    private long lastEmptyVersion;
    private long waitMeasuredAt = System.nanoTime();
    private long workerWaitNanos;
    private long cooldownWaitNanos;
    private int waitingWorkers;
    private int cooldownWaiters;

    synchronized void offer(Task task) {
        if (queued + inFlight >= WINDOW_SIZE) {
            throw new IllegalStateException("Crawler frontier window is full");
        }
        HostQueue host = hosts.computeIfAbsent(task.host(), ignored -> new HostQueue());
        host.tasks.addLast(task);
        queued++;
        if (host.inFlight == null && pendingHosts.putIfAbsent(task.host(), host) == null) {
            notifyAll();
        }
    }

    Task take() throws InterruptedException {
        return take(null);
    }

    Task take(Loader loader) throws InterruptedException {
        while (true) {
            Refill refill;
            synchronized (this) {
                if (takingFinished) {
                    return null;
                }
                long earliest = Long.MAX_VALUE;
                long nowNanos = System.nanoTime();
                long nowMillis = System.currentTimeMillis();
                Iterator<HostQueue> iterator = pendingHosts.values().iterator();
                while (iterator.hasNext()) {
                    HostQueue host = iterator.next();
                    long waitNanos = remainingCooldown(host, nowNanos, nowMillis);
                    if (waitNanos <= 0 && !host.networkInUse && !host.suspended) {
                        iterator.remove();
                        host.inFlight = host.tasks.removeFirst();
                        queued--;
                        inFlight++;
                        return host.inFlight;
                    }
                    if (waitNanos > 0 && !host.suspended) {
                        earliest = Math.min(earliest, waitNanos);
                    }
                }
                if (loader == null && queued == 0 && inFlight == 0) {
                    return null;
                }
                Set<String> excluded = new HashSet<>();
                if (loader != null && !loading) {
                    for (var entry : hosts.entrySet()) {
                        HostQueue host = entry.getValue();
                        long wait = remainingCooldown(host, nowNanos, nowMillis);
                        if (host.inFlight != null || host.networkInUse || host.suspended
                                || ((!host.tasks.isEmpty() || host.parked) && wait > 0)) {
                            excluded.add(entry.getKey());
                        }
                        if (host.parked && wait > 0 && !host.suspended) {
                            earliest = Math.min(earliest, wait);
                        }
                    }
                }
                boolean alreadyScanned = excluded.equals(lastEmptyHosts) && discoveryVersion == lastEmptyVersion;
                if (loader != null && !loading && !alreadyScanned) {
                    refill = planRefill(excluded);
                } else {
                    if (!loading && queued == 0 && inFlight == 0 && earliest == Long.MAX_VALUE) {
                        drained = true;
                        return null;
                    }
                    awaitNextHost(earliest, earliest != Long.MAX_VALUE);
                    continue;
                }
            }
            List<Task> loaded = null;
            try {
                loaded = loader.load(refill.resident(), refill.excluded(), refill.limit());
            } finally {
                completeRefill(refill, loaded);
            }
        }
    }

    private record Refill(Set<String> resident, Set<String> excluded, int limit, long discoveryVersion) { }

    private Refill planRefill(Set<String> excluded) {
        // Park the cooled tails when they occupy the window. They stay queued in MongoDB.
        if (queued + inFlight > WINDOW_SIZE - REFILL_SIZE) {
            for (String hostName : excluded) {
                HostQueue host = hosts.get(hostName);
                if (!host.tasks.isEmpty()) {
                    host.parked = true;
                    queued -= host.tasks.size();
                    host.tasks.clear();
                    pendingHosts.remove(hostName);
                }
            }
        }
        Set<String> resident = new HashSet<>();
        for (HostQueue host : hosts.values()) {
            if (host.inFlight != null) {
                resident.add(host.inFlight.url());
            }
            host.tasks.forEach(task -> resident.add(task.url()));
        }
        loading = true;
        return new Refill(resident, excluded, Math.min(REFILL_SIZE, WINDOW_SIZE - queued - inFlight), discoveryVersion);
    }

    private synchronized void completeRefill(Refill refill, List<Task> loaded) {
        try {
            if (loaded == null || takingFinished) {
                return;
            }
            for (Task task : loaded) {
                hosts.computeIfAbsent(task.host(), ignored -> new HostQueue()).parked = false;
                offer(task);
            }
            if (loaded.isEmpty()) {
                lastEmptyHosts = refill.excluded();
                lastEmptyVersion = refill.discoveryVersion();
                hosts.forEach((name, host) -> host.parked &= refill.excluded().contains(name));
            } else {
                lastEmptyHosts = null;
            }
        } finally {
            loading = false;
            notifyAll();
        }
    }

    synchronized void discovered() {
        discoveryVersion++;
        notifyAll();
    }

    synchronized void retryAfterSettlement(Task task) {
        hosts.get(task.host()).requeueHead = new Task(task.url(), task.host(), task.depth(), task.redirects(), true);
    }

    synchronized boolean drained() {
        return drained;
    }

    synchronized void defer(Task task, long readyAt) {
        HostQueue host = hosts.get(task.host());
        host.requeueHead = task;
        updateCooldown(host, readyAt);
        notifyAll();
    }

    synchronized void suspend(Task task) {
        HostQueue host = hosts.get(task.host());
        host.suspended = true;
        queued -= host.tasks.size();
        host.tasks.clear();
        pendingHosts.remove(task.host());
        notifyAll();
    }

    synchronized void restoreCooldown(String hostName, long readyAt) {
        updateCooldown(hosts.computeIfAbsent(hostName, ignored -> new HostQueue()), readyAt);
    }

    synchronized void restorePacing(String hostName, long readyAt, HostPacing pacing) {
        HostQueue host = hosts.computeIfAbsent(hostName, ignored -> new HostQueue());
        host.pacing = pacing;
        updateCooldown(host, readyAt);
    }

    synchronized HostPacing pacing(String hostName) {
        return hosts.computeIfAbsent(hostName, ignored -> new HostQueue()).pacing;
    }

    /** Acquires only the outbound request slot. A robots redirect never waits holding another slot. */
    synchronized long acquireNetwork(String hostName) {
        HostQueue host = hosts.computeIfAbsent(hostName, ignored -> new HostQueue());
        long nowMillis = System.currentTimeMillis();
        long wait = remainingCooldown(host, System.nanoTime(), nowMillis);
        if (host.networkInUse || wait > 0) {
            long waitMs = Math.min(TimeUnit.NANOSECONDS.toMillis(Math.max(0, wait)) + 1, 500);
            return Math.max(host.readyAtMillis, nowMillis + Math.max(50, waitMs));
        }
        host.networkInUse = true;
        return 0;
    }

    synchronized void releaseNetwork(String hostName, long startedAt, long readyAt) {
        HostQueue host = hosts.get(hostName);
        host.lastRequestStartedAt = Math.max(host.lastRequestStartedAt, startedAt);
        updateCooldown(host, readyAt);
        host.networkInUse = false;
        notifyAll();
    }

    synchronized long robotsDelay(String hostName) {
        return hosts.get(hostName).crawlDelayMs;
    }

    synchronized void learnCrawlDelay(String hostName, long delay) {
        HostQueue host = hosts.get(hostName);
        host.crawlDelayMs = Math.max(host.crawlDelayMs, delay);
        long startedAt = host.lastRequestStartedAt;
        if (startedAt != 0 && host.crawlDelayMs > 0) {
            updateCooldown(host, startedAt + Math.min(host.crawlDelayMs, Long.MAX_VALUE - startedAt));
        }
    }

    synchronized void applySettlement(Task task, HostPacing.Checkpoint checkpoint, List<Task> queuedTasks) {
        if (checkpoint != null) {
            restorePacing(task.host(), checkpoint.readyAt(), checkpoint.pacing());
        }
        for (Task next : queuedTasks) {
            if (next.retriedAfterBackoff()) {
                hosts.get(next.host()).tasks.addFirst(next);
                queued++;
            } else {
                offer(next);
            }
        }
    }

    synchronized void complete(Task task) {
        HostQueue host = hosts.get(task.host());
        host.inFlight = null;
        inFlight--;
        if (host.requeueHead != null) {
            host.tasks.addFirst(host.requeueHead);
            host.requeueHead = null;
            queued++;
        }
        if (!host.tasks.isEmpty()) {
            pendingHosts.put(task.host(), host);
        }
        notifyAll();
    }

    synchronized int size() {
        return queued;
    }

    synchronized void finishTaking() {
        takingFinished = true;
        notifyAll();
    }

    synchronized Activity activity() {
        long nowNanos = System.nanoTime();
        long nowMillis = System.currentTimeMillis();
        measureWaits(nowNanos);
        int cooling = 0;
        long longest = 0;
        for (HostQueue host : pendingHosts.values()) {
            long remaining = remainingCooldown(host, nowNanos, nowMillis);
            if (remaining > 0) {
                cooling++;
                longest = Math.max(longest, remaining);
            }
        }
        return new Activity(queued, pendingHosts.size() - cooling, inFlight, cooling,
                TimeUnit.NANOSECONDS.toMillis(longest), waitingWorkers, cooldownWaiters,
                workerWaitNanos, cooldownWaitNanos);
    }

    private void awaitNextHost(long earliest, boolean cooling) throws InterruptedException {
        measureWaits(System.nanoTime());
        waitingWorkers++;
        if (cooling) {
            cooldownWaiters++;
        }
        try {
            if (cooling) {
                TimeUnit.NANOSECONDS.timedWait(this, Math.min(earliest, CLOCK_CHECK_INTERVAL_NANOS));
            } else {
                wait();
            }
        } finally {
            measureWaits(System.nanoTime());
            waitingWorkers--;
            if (cooling) {
                cooldownWaiters--;
            }
        }
    }

    private void measureWaits(long nowNanos) {
        long elapsed = nowNanos - waitMeasuredAt;
        workerWaitNanos += elapsed * waitingWorkers;
        cooldownWaitNanos += elapsed * cooldownWaiters;
        waitMeasuredAt = nowNanos;
    }

    private static long remainingCooldown(HostQueue host, long nowNanos, long nowMillis) {
        // Retain the full absolute deadline, including server-specified waits longer than a day.
        return Math.max(host.nextFetchAtNanos - nowNanos,
                TimeUnit.MILLISECONDS.toNanos(host.readyAtMillis - nowMillis));
    }

    private static void updateCooldown(HostQueue host, long readyAt) {
        if (readyAt <= host.readyAtMillis) {
            return;
        }
        host.readyAtMillis = readyAt;
        long nowNanos = System.nanoTime();
        long delayMillis = Math.clamp(readyAt - System.currentTimeMillis(), 0, MAX_MONOTONIC_COOLDOWN_MS);
        long delayNanos = TimeUnit.MILLISECONDS.toNanos(delayMillis);
        if (delayNanos > host.nextFetchAtNanos - nowNanos) {
            host.nextFetchAtNanos = nowNanos + delayNanos;
        }
    }
}
