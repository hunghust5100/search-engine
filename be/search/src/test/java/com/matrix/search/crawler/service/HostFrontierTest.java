package com.matrix.search.crawler.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class HostFrontierTest {

    @Test
    void claimsOtherHostsWhileAnEarlierHostIsBusyOrDelayed() throws InterruptedException {
        HostFrontier frontier = new HostFrontier();
        HostFrontier.Task first = new HostFrontier.Task("https://hust.edu.vn/first", 1, 0);
        HostFrontier.Task second = new HostFrontier.Task("https://hust.edu.vn/second", 1, 0);
        HostFrontier.Task library = new HostFrontier.Task("https://library.hust.edu.vn/", 1, 0);
        HostFrontier.Task news = new HostFrontier.Task("https://news.hust.edu.vn/", 1, 0);
        frontier.offer(first);
        frontier.offer(second);
        frontier.offer(library);
        frontier.offer(news);

        assertThat(frontier.take()).isEqualTo(first);
        assertThat(frontier.take()).isEqualTo(library);
        frontier.restoreCooldown(first.host(), System.currentTimeMillis() + 60_000);
        frontier.complete(first);
        frontier.complete(library);
        assertThat(frontier.take()).isEqualTo(news);

        frontier.finishTaking();
        assertThat(frontier.take()).isNull();
        assertThat(frontier.size()).isEqualTo(1);
        frontier.complete(news);
    }

    @Test
    void closesNaturallyAfterTheLastTaskCompletes() throws InterruptedException {
        HostFrontier frontier = new HostFrontier();
        HostFrontier.Task seed = new HostFrontier.Task("https://hust.edu.vn/", 0, 0);
        frontier.offer(seed);
        assertThat(frontier.take()).isEqualTo(seed);
        frontier.complete(seed);
        assertThat(frontier.take()).isNull();
    }

    @Test
    void restoresAnUnexpiredLongCooldownWithoutBlockingOtherHosts() throws InterruptedException {
        HostFrontier frontier = new HostFrontier();
        HostFrontier.Task cooling = new HostFrontier.Task("https://hust.edu.vn/cooling", 0, 0);
        HostFrontier.Task ready = new HostFrontier.Task("https://news.hust.edu.vn/", 0, 0);
        frontier.offer(cooling);
        frontier.offer(ready);
        HostPacing pacing = new HostPacing(2, 4);
        frontier.restorePacing(cooling.host(), System.currentTimeMillis() + TimeUnit.DAYS.toMillis(3), pacing);

        HostFrontier.Activity activity = frontier.activity();
        assertThat(activity.readyHosts()).isOne();
        assertThat(activity.coolingHosts()).isOne();
        assertThat(activity.longestCooldownMs()).isGreaterThan(TimeUnit.DAYS.toMillis(2));
        assertThat(frontier.pacing(cooling.host())).isEqualTo(pacing);
        assertThat(frontier.take()).isEqualTo(ready);
        frontier.complete(ready);
    }

    @Test
    void appliesCommittedPacingAndKeepsRetryAtTheHeadOfTheHostQueue() throws InterruptedException {
        HostFrontier frontier = new HostFrontier();
        HostFrontier.Task first = new HostFrontier.Task("https://hust.edu.vn/first", 0, 0);
        HostFrontier.Task second = new HostFrontier.Task("https://hust.edu.vn/second", 0, 0);
        HostFrontier.Task retry = new HostFrontier.Task(first.url(), first.host(), 0, 0, true);
        frontier.offer(first);
        frontier.offer(second);
        assertThat(frontier.take()).isEqualTo(first);
        HostPacing pacing = new HostPacing(1, 0);
        frontier.applySettlement(first, new HostPacing.Checkpoint(0, pacing), List.of(retry));
        frontier.complete(first);

        assertThat(frontier.take()).isEqualTo(retry);
        assertThat(frontier.pacing(retry.host())).isEqualTo(pacing);
        frontier.complete(retry);
        assertThat(frontier.take()).isEqualTo(second);
        frontier.complete(second);
    }

    @Test
    void reportsWorkersThatAreStillWaitingForCooldowns() throws InterruptedException {
        HostFrontier frontier = new HostFrontier();
        HostFrontier.Task delayed = new HostFrontier.Task("https://hust.edu.vn/delayed", 0, 0);
        frontier.offer(delayed);
        frontier.restoreCooldown(delayed.host(), System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(1));
        Thread worker = Thread.ofVirtual().start(() -> {
            try {
                frontier.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                HostFrontier.Activity activity = frontier.activity();
                while (activity.cooldownWaiters() == 0) {
                    Thread.sleep(1);
                    activity = frontier.activity();
                }
                assertThat(activity.waitingWorkers()).isOne();
                assertThat(activity.workerWaitNanos()).isEqualTo(activity.cooldownWaitNanos()).isPositive();
                assertThat(activity.activeHosts()).isZero();
            });
        } finally {
            frontier.finishTaking();
            worker.join();
        }
        assertThat(frontier.activity().waitingWorkers()).isZero();
    }

    @Test
    void boundedWindowPagesPastACoolingHostAndKeepsDeferredHeadFirst() throws InterruptedException {
        HostFrontier frontier = new HostFrontier();
        HostFrontier.Task other = new HostFrontier.Task("https://other.hust.edu.vn/", 0, 0);
        List<HostFrontier.Task> durable = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            durable.add(new HostFrontier.Task("https://hust.edu.vn/" + i, 0, 0));
        }
        durable.add(other);
        AtomicInteger reads = new AtomicInteger();
        HostFrontier.Loader load = (resident, excluded, limit) -> {
            assertThat(resident.size() + limit).isLessThanOrEqualTo(HostFrontier.WINDOW_SIZE);
            reads.incrementAndGet();
            return durable.stream().filter(task -> !excluded.contains(task.host()) && !resident.contains(task.url()))
                    .limit(limit).toList();
        };
        HostFrontier.Task first = frontier.take(load);
        assertThat(first).isEqualTo(durable.getFirst());
        frontier.defer(first, System.currentTimeMillis() + 500);
        frontier.complete(first);

        assertThat(frontier.take(load)).isEqualTo(other);
        durable.remove(other);
        frontier.complete(other);
        assertThat(frontier.take(load)).isEqualTo(first);
        assertThat(reads.get()).isLessThan(10);
        frontier.complete(first);
    }
}
