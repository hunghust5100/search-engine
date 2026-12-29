package com.matrix.search.crawler.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** In-memory counters for one active stretch of a crawl session. */
final class CrawlMetrics {

    record Interval(double seconds, long totalAttempts, double attemptsPerSecond, long totalSettlements,
                    double settlementsPerSecond, double reserveMeanMs, double reserveMaxMs,
                    double settleMeanMs, double settleMaxMs, double settleQueueMeanMs,
                    List<String> hostResponses, long otherResponses, long discoveryLimitedPages) { }

    private static final int MAX_STATUS_BUCKETS = 512;
    private static final int MAX_REPORTED_BUCKETS = 24;

    private record ResponseKey(String host, String status, boolean robots) {
        String label() {
            return host + (robots ? "/robots=" : "/") + status;
        }
    }

    private long lastReportedAt;
    private long totalAttempts;
    private long attemptsSinceReport;
    private long totalSettlements;
    private long settlementsSinceReport;
    private final Latency reservations = new Latency();
    private final Latency settlements = new Latency();
    private final Latency settlementQueue = new Latency();
    private final Map<ResponseKey, Long> responses = new HashMap<>();
    private long untrackedResponses;
    private long limitedPages;

    void start(long startedAtNanos) {
        lastReportedAt = startedAtNanos;
    }

    synchronized void fetching() {
        totalAttempts++;
        attemptsSinceReport++;
    }

    synchronized void reserved(long nanos) {
        reservations.add(nanos);
    }

    synchronized void response(String host, Integer status, boolean robots) {
        if (status != null && status >= 200 && status < 300 && status != 206) {
            return;
        }
        ResponseKey key = new ResponseKey(host, status == null ? "IO_ERROR" : status.toString(), robots);
        if (responses.size() < MAX_STATUS_BUCKETS || responses.containsKey(key)) {
            responses.merge(key, 1L, Long::sum);
        } else {
            untrackedResponses++;
        }
    }

    synchronized void discoveryLimited() {
        limitedPages++;
    }

    synchronized void settled(long nanos, long queueNanos, boolean committed) {
        settlements.add(nanos);
        settlementQueue.add(queueNanos);
        if (committed) {
            totalSettlements++;
            settlementsSinceReport++;
        }
    }

    synchronized Interval report(long now) {
        double seconds = Math.max(1L, now - lastReportedAt) / (double) TimeUnit.SECONDS.toNanos(1);
        List<Map.Entry<ResponseKey, Long>> sorted = responses.entrySet().stream()
                .sorted(Map.Entry.<ResponseKey, Long>comparingByValue().reversed()
                        .thenComparing(entry -> entry.getKey().label()))
                .toList();
        List<String> statuses = sorted.stream().limit(MAX_REPORTED_BUCKETS)
                .map(entry -> entry.getKey().label() + ":" + entry.getValue()).toList();
        long other = untrackedResponses
                + sorted.stream().skip(MAX_REPORTED_BUCKETS).mapToLong(Map.Entry::getValue).sum();
        Interval sample = new Interval(seconds, totalAttempts, attemptsSinceReport / seconds,
                totalSettlements, settlementsSinceReport / seconds, reservations.meanMillis(),
                reservations.maxMillis(), settlements.meanMillis(), settlements.maxMillis(),
                settlementQueue.meanMillis(), statuses, other, limitedPages);
        attemptsSinceReport = 0;
        settlementsSinceReport = 0;
        reservations.clear();
        settlements.clear();
        settlementQueue.clear();
        responses.clear();
        untrackedResponses = 0;
        limitedPages = 0;
        lastReportedAt = now;
        return sample;
    }

    private static final class Latency {
        private long count;
        private long totalNanos;
        private long maxNanos;

        void add(long nanos) {
            count++;
            totalNanos += nanos;
            maxNanos = Math.max(maxNanos, nanos);
        }

        double meanMillis() {
            return count == 0 ? 0 : totalNanos / (double) TimeUnit.MILLISECONDS.toNanos(1) / count;
        }

        double maxMillis() {
            return maxNanos / (double) TimeUnit.MILLISECONDS.toNanos(1);
        }

        void clear() {
            count = 0;
            totalNanos = 0;
            maxNanos = 0;
        }
    }
}
