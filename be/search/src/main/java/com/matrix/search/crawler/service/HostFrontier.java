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

    synchronized void fetched(Task task, long delayMs) {
        hosts.get(task.host()).nextFetchAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs);
    }

    synchronized void deferAfterBackoff(Task task, long delayMs) {
        HostQueue host = hosts.get(task.host());
        long resumeAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs);
        if (resumeAt - host.nextFetchAt > 0) {
            host.nextFetchAt = resumeAt;
        }
        if (!budgetExhausted && !task.retriedAfterBackoff()) {
            host.tasks.addFirst(new Task(task.url(), task.host(), task.depth(), task.redirects(), true));
            queued++;
        }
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
