package com.matrix.search.crawler.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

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
}
