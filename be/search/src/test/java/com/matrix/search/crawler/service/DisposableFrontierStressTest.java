package com.matrix.search.crawler.service;

import com.matrix.search.crawler.domain.DomainPolicy;
import com.matrix.search.crawler.model.CrawlState;
import com.matrix.search.crawler.service.CrawlSessionStore.Settings;
import com.matrix.search.crawler.service.HostFrontier.Task;
import com.matrix.search.support.MongoIntegrationTest;
import com.mongodb.MongoException;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@SpringBootTest
class DisposableFrontierStressTest extends MongoIntegrationTest {
    @Autowired CrawlSessionStore sessions;
    @Autowired MongoTemplate mongo;

    @Test
    void refillsAcrossSixHundredThousandCooledUrlsUnderNarrowHeap() throws InterruptedException {
        int history = 600_000;
        Task seed = new Task("https://cooled.hust.edu.vn/seed", 0, 0);
        String id = sessions.create(settings(seed, 30_000), Set.of(seed.host()));
        var records = mongo.getCollection("crawl_urls");
        String base = "https://cooled.hust.edu.vn/" + "queued-path-".repeat(7);
        long before = System.nanoTime();
        for (int start = 0; start < history; start += 1_000) {
            List<Document> batch = new ArrayList<>(1_000);
            for (int next = start; next < start + 1_000; next++) {
                batch.add(row(id, new Task(base + next, 1, 0), next + 1L));
            }
            records.insertMany(batch);
        }
        Task ready = new Task("https://ready.hust.edu.vn/first", 1, 0);
        records.insertOne(row(id, ready, history + 2L));
        long readyAt = System.currentTimeMillis() + 120_000;
        sessions.saveHostCooldown(id, seed.host(), readyAt, null);

        var resident = sessions.refill(id, Set.of(), Set.of(), 5_000);
        assertThat(resident).hasSize(1_024);
        assertThat(resident).allMatch(task -> seed.host().equals(task.host()));
        assertThat(sessions.readHostState(id, seed.host()).readyAt()).isEqualTo(readyAt);
        var frontier = new HostFrontier();
        try {
            Task taken = frontier.take((residentUrls, excludeHosts, limit) -> {
                var window = sessions.refill(id, residentUrls, excludeHosts, limit);
                for (Task task : window) {
                    var pacing = sessions.readHostState(id, task.host());
                    frontier.restorePacing(task.host(), pacing.readyAt(), pacing.pacing());
                }
                return window;
            });
            assertThat(taken).isEqualTo(ready);
            frontier.complete(taken);
        } finally {
            frontier.finishTaking();
        }
        assertThat(records.countDocuments(new Document("runId", id))).isEqualTo(history + 2L);
        System.out.printf("Stress queue %,d rows; bounded refill %,d; heap %,d bytes; time %.1fs%n",
                history + 2, resident.size(), Runtime.getRuntime().maxMemory(), (System.nanoTime() - before) / 1.0e9);
        sessions.finish(id, CrawlState.STOPPED);
    }

    @Test
    void recoversFromACommitConnectionDropWithoutDoubleChargingTheClaim() {
        var admin = mongo.getMongoDatabaseFactory().getMongoDatabase("admin");
        boolean failPointsSupported;
        try {
            admin.runCommand(new Document("configureFailPoint", "failCommand").append("mode", "off"));
            failPointsSupported = true;
        } catch (MongoException ex) {
            failPointsSupported = false;
        }
        assumeTrue(failPointsSupported, "MongoDB test commands (enableTestCommands) are not enabled");

        Task seed = new Task("https://uncertain.hust.edu.vn/seed", 0, 0);
        String id = sessions.create(settings(seed, 3), Set.of(seed.host()));
        var failure = new Document("configureFailPoint", "failCommand").append("mode", new Document("times", 2))
                .append("data", new Document("failCommands", List.of("commitTransaction"))
                        .append("closeConnection", true));
        admin.runCommand(failure);
        try {
            assertThat(sessions.reserveFetch(id, seed, 0L)).isEqualTo(2L);
            assertThat(sessions.latest().status().getPageFetchAttempts()).isOne();
            assertThat(sessions.latest().status().getUrlsQueued()).isZero();
            assertThat(mongo.getCollection("crawl_urls").find(new Document("runId", id)).first().getString("state"))
                    .isEqualTo("FETCHING");
        } finally {
            admin.runCommand(new Document("configureFailPoint", "failCommand").append("mode", "off"));
        }
        sessions.finish(id, CrawlState.STOPPED);
    }

    private static Document row(String id, Task task, long sequence) {
        return new Document("runId", id).append("state", "QUEUED").append("url", task.url())
                .append("host", task.host()).append("depth", task.depth()).append("redirects", 0)
                .append("retried", false).append("sequence", sequence);
    }

    private static Settings settings(Task seed, int budget) {
        return new Settings(List.of(seed.url()), budget, 3, 8, "hust.edu.vn", false, 0, 200, "DisposableTest",
                new DomainPolicy(Set.of(), Set.of(), 5, 0.2));
    }
}
