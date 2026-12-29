package com.matrix.search.crawler.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class CrawlMetricsTest {

    @Test
    void reportsIntervalThroughputAndLatencyWithCumulativeTotals() {
        CrawlMetrics metrics = new CrawlMetrics();
        metrics.start(0);
        metrics.fetching();
        metrics.fetching();
        metrics.reserved(TimeUnit.MILLISECONDS.toNanos(3));
        metrics.reserved(TimeUnit.MILLISECONDS.toNanos(7));
        metrics.settled(TimeUnit.MILLISECONDS.toNanos(4), TimeUnit.MILLISECONDS.toNanos(2), true);
        metrics.settled(TimeUnit.MILLISECONDS.toNanos(8), TimeUnit.MILLISECONDS.toNanos(6), false);

        var first = metrics.report(TimeUnit.SECONDS.toNanos(2));
        assertThat(first.totalAttempts()).isEqualTo(2);
        assertThat(first.attemptsPerSecond()).isEqualTo(1);
        assertThat(first.totalSettlements()).isOne();
        assertThat(first.settlementsPerSecond()).isEqualTo(0.5);
        assertThat(first.reserveMeanMs()).isEqualTo(5);
        assertThat(first.reserveMaxMs()).isEqualTo(7);
        assertThat(first.settleMeanMs()).isEqualTo(6);
        assertThat(first.settleMaxMs()).isEqualTo(8);
        assertThat(first.settleQueueMeanMs()).isEqualTo(4);

        var idle = metrics.report(TimeUnit.SECONDS.toNanos(4));
        assertThat(idle.totalAttempts()).isEqualTo(2);
        assertThat(idle.totalSettlements()).isOne();
        assertThat(idle.attemptsPerSecond()).isZero();
        assertThat(idle.settleMaxMs()).isZero();
    }
}
