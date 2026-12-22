package com.matrix.search.crawler.service;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * FIFO within a host, round-robin across eligible hosts. Workers only claim a host
 * when it has no in-flight task and its next fetch time has arrived.
 */
final class HostFrontier {

    private static final long MAX_COOLDOWN_WAIT_MS = TimeUnit.HOURS.toMillis(24);

    record Task(String url, String host, int depth, int redirects, boolean retriedAfterBackoff) {
        Task(String url, int depth, int redirects) {
            this(url, URI.create(url).getHost(), depth, redirects, false);
        }
    }

    private static final class HostQueue {
        private final ArrayDeque<Task> tasks = new ArrayDeque<>();
        private boolean inFlight;
        private long nextFetchAt = System.nanoTime();
    }

    private final Map<String, HostQueue> hosts = new HashMap<>();
    private final Map<String, HostQueue> pendingHosts = new LinkedHashMap<>();
    private int queued;
    private int inFlight;
    private boolean budgetExhausted;

    synchronized void offer(Task task) {
        HostQueue host = hosts.computeIfAbsent(task.host(), ignored -> new HostQueue());
        host.tasks.addLast(task);
        queued++;
        if (!host.inFlight && pendingHosts.putIfAbsent(task.host(), host) == null) {
            notifyAll();
        }
    }

    synchronized Task take() throws InterruptedException {
        while (!budgetExhausted && (queued > 0 || inFlight > 0)) {
            long earliest = Long.MAX_VALUE;
            long now = System.nanoTime();
            Iterator<HostQueue> iterator = pendingHosts.values().iterator();
            while (iterator.hasNext()) {
                HostQueue host = iterator.next();
                long waitNanos = host.nextFetchAt - now;
                if (waitNanos <= 0) {
                    iterator.remove();
                    host.inFlight = true;
                    queued--;
                    inFlight++;
                    return host.tasks.removeFirst();
                }
                earliest = Math.min(earliest, waitNanos);
            }
            if (earliest == Long.MAX_VALUE) {
                wait();
            } else {
                TimeUnit.NANOSECONDS.timedWait(this, earliest);
            }
        }
        return null;
    }

    synchronized void restoreCooldown(String hostName, long readyAt) {
        HostQueue host = hosts.computeIfAbsent(hostName, ignored -> new HostQueue());
        long delayMs = Math.max(0L, readyAt - System.currentTimeMillis());
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.min(delayMs, MAX_COOLDOWN_WAIT_MS));
        if (deadline - host.nextFetchAt > 0) {
            host.nextFetchAt = deadline;
        }
    }

    synchronized void offerRetry(Task task) {
        hosts.get(task.host()).tasks.addFirst(task);
        queued++;
    }

    synchronized void complete(Task task) {
        HostQueue host = hosts.get(task.host());
        host.inFlight = false;
        inFlight--;
        if (!host.tasks.isEmpty()) {
            pendingHosts.put(task.host(), host);
        }
        notifyAll();
    }

    synchronized int size() {
        return queued;
    }

    synchronized void finishTaking() {
        budgetExhausted = true;
        notifyAll();
    }
}
