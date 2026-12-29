package com.matrix.search.crawler.service;

import com.matrix.search.crawler.domain.DomainInventory;
import com.matrix.search.crawler.domain.DomainOutcome;
import com.matrix.search.crawler.domain.DomainPolicy;
import com.matrix.search.crawler.dto.RawCrawledPage;
import com.matrix.search.crawler.model.CrawlState;
import com.matrix.search.crawler.service.CrawlSessionStore.Result;
import com.matrix.search.crawler.service.CrawlSessionStore.Settings;
import com.matrix.search.crawler.service.HostFrontier.Task;
import com.matrix.search.document.repository.WebDocumentRepository;
import com.matrix.search.document.service.DocumentService;
import com.matrix.search.storage.MongoBackendLease;
import com.matrix.search.support.MongoIntegrationTest;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.mongodb.autoconfigure.MongoClientSettingsBuilderCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Import(CrawlSessionStoreTest.MeasurementConfig.class)
class CrawlSessionStoreTest extends MongoIntegrationTest {

    @Autowired
    private CrawlSessionStore sessions;
    @Autowired
    private MongoTemplate mongo;
    @Autowired
    private DomainInventory inventory;
    @Autowired
    private MongoBackendLease lease;
    @Autowired
    private DocumentService documents;
    @Autowired
    private WebDocumentRepository repository;
    @Autowired
    private CheckpointCommands commands;

    @Test
    void preservesRetryCooldownAndReplaysOnlyUnsettledTasks() throws InterruptedException {
        Task limited = new Task("https://hust.edu.vn/recovery-limited", 0, 0);
        Task interrupted = new Task("https://news.hust.edu.vn/recovery-page", 0, 0);
        Task found = new Task("https://library.hust.edu.vn/recovery-link", 2, 1);
        DomainPolicy policy = new DomainPolicy(Set.of(), Set.of("blocked.hust.edu.vn"), 3, 0.4);
        Settings settings = new Settings(List.of(limited.url(), interrupted.url()), 4, 3, 2,
                "hust.edu.vn", true, 300L, 5_000, "RecoveryTest", policy);
        String id = sessions.create(settings, Set.of(limited.host(), interrupted.host()));

        long retryAt = System.currentTimeMillis() + 60_000;
        assertThat(sessions.reserveFetch(id, limited, 0L)).isEqualTo(3);
        assertThat(sessions.reserveFetch(id, interrupted, 0L)).isEqualTo(2);
        assertThat(sessions.settle(id, limited, new Result(DomainOutcome.RATE_LIMITED, 429,
                List.of(), Set.of(), retryAt, null), policy, null,
                new HostPacing.Checkpoint(retryAt, new HostPacing(1, 0))).queued())
                .containsExactly(new Task(limited.url(), limited.host(), 0, 0, true));

        CrawlSessionStore recovered = new CrawlSessionStore(mongo, inventory, lease);
        recovered.initialize();
        var last = recovered.latest();
        assertThat(last.id()).isEqualTo(id);
        assertThat(last.settings()).isEqualTo(settings);
        assertThat(last.status().getState()).isEqualTo(CrawlState.STOPPED);
        assertThat(last.status().isResumable()).isTrue();
        assertThat(last.status().getPageFetchAttempts()).isEqualTo(2);
        assertThat(last.status().getInterruptedFetchAttempts()).isOne();
        assertThat(last.status().getPageRequestsBackedOff()).isEqualTo(1);
        assertThat(last.status().getUrlsQueued()).isEqualTo(2);

        assertThat(recovered.readHostState(id, limited.host()))
                .isEqualTo(new HostPacing.Checkpoint(retryAt, new HostPacing(1, 0)));
        assertThat(recovered.refill(id, Set.of(), Set.of(limited.host()), 2)).containsExactly(interrupted);

        recovered.resume(id);
        assertThat(recovered.reserveFetch(id, interrupted, 0L)).isOne();
        RawCrawledPage page = RawCrawledPage.builder().url(interrupted.url()).subdomain(interrupted.host())
                .httpStatus(200).rawHtml("<html><article>MongoDB recovery regression test.</article></html>")
                .crawledAt(Instant.now()).build();
        Result fetched = new Result(DomainOutcome.HTML_UNASSESSED, 200, List.of(found),
                Set.of(found.host()), 0L, page);
        assertThatThrownBy(() -> recovered.settle(id, interrupted, fetched, policy, () -> {
            storePage(page);
            throw new IllegalStateException("Simulated failure after document save");
        }, null)).hasMessage("Simulated failure after document save");
        assertThat(repository.findByUrl(interrupted.url())).isEmpty();
        assertThat(recovered.latest().status().getUrlsDiscovered()).isEqualTo(2);

        recovered.recordPersistenceFailure(id);
        recovered.finish(id, CrawlState.FAILED);
        assertThat(recovered.latest().status().isResumable()).isTrue();
        assertThat(recovered.latest().status().getPagesFailedPersistence()).isEqualTo(1);
        recovered.resume(id);
        recovered.reserveFetch(id, interrupted, 0L);
        assertThat(recovered.settle(id, interrupted, fetched, policy, () -> storePage(page), null).queued())
                .containsExactly(found);
        assertThat(repository.findByUrl(interrupted.url())).isPresent();
        assertThat(recovered.latest().status().getPagesStored()).isEqualTo(1);
        assertThat(recovered.latest().status().getUrlsDiscovered()).isEqualTo(3);

        assertThat(recovered.finish(id, CrawlState.STOPPED)).isEqualTo(CrawlState.COMPLETED);
        assertThat(recovered.latest().status().isResumable()).isFalse();
        assertThat(recovered.refill(id, Set.of(), Set.of(limited.host()), 2)).containsExactly(found);
        assertThat(recovered.pendingExportRunId()).contains(id);
        recovered.markExportComplete(id);
    }

    @Test
    void restoresNonzeroHostPacingWhenTheLastCooldownHasAlreadyExpired() throws InterruptedException {
        Task task = new Task("https://paced.hust.edu.vn/expired-cooldown", 0, 0);
        DomainPolicy policy = new DomainPolicy(Set.of(), Set.of(), 5, 0.2);
        Settings settings = new Settings(List.of(task.url()), 3, 3, 1,
                "hust.edu.vn", false, 0L, 5_000, "ExpiredCooldownTest", policy);
        String id = sessions.create(settings, Set.of(task.host()));
        assertThat(sessions.reserveFetch(id, task, 0L)).isEqualTo(2);

        long expiredAt = System.currentTimeMillis() - 1_000L;
        HostPacing pacing = new HostPacing(2, 0);
        sessions.settle(id, task, new Result(DomainOutcome.RATE_LIMITED, 429, List.of(), Set.of(), expiredAt, null),
                policy, null, new HostPacing.Checkpoint(expiredAt, pacing));
        sessions.finish(id, CrawlState.STOPPED);

        assertThat(sessions.readHostState(id, task.host()).pacing()).isEqualTo(pacing);
        assertThat(sessions.refill(id, Set.of(), Set.of(), 1))
                .containsExactly(new Task(task.url(), task.host(), 0, 0, true));
    }

    @Test
    void parallelReservationsStopAtBudgetAndKeepUnsettledChargesAcrossRecovery() throws Exception {
        int budget = 16;
        List<Task> tasks = IntStream.range(0, 32)
                .mapToObj(i -> new Task("https://concurrent.hust.edu.vn/task/" + i, 0, 0)).toList();
        DomainPolicy policy = new DomainPolicy(Set.of(), Set.of(), 5, 0.2);
        Settings settings = new Settings(tasks.stream().map(Task::url).toList(), budget, 3, 8,
                "hust.edu.vn", true, 0L, 5_000, "BudgetTest", policy);
        String id = sessions.create(settings, Set.of(tasks.getFirst().host()));
        try (var workers = Executors.newFixedThreadPool(8)) {
            List<Callable<Long>> reservations = tasks.stream()
                    .<Callable<Long>>map(task -> () -> sessions.reserveFetch(id, task, 0L)).toList();
            var results = workers.invokeAll(reservations);
            long reserved = 0;
            for (var result : results) {
                if (result.get() >= 0) {
                    reserved++;
                }
            }
            assertThat(reserved).isEqualTo(budget);
        }
        assertThat(sessions.latest().status().getPageFetchAttempts()).isEqualTo(budget);
        assertThat(sessions.latest().status().getUrlsQueued()).isEqualTo(tasks.size() - budget);

        CrawlSessionStore recovered = new CrawlSessionStore(mongo, inventory, lease);
        recovered.initialize();
        assertThat(recovered.finish(id, CrawlState.STOPPED)).isEqualTo(CrawlState.COMPLETED);
        assertThat(sessions.latest().status().getPageFetchAttempts()).isEqualTo(budget);
        assertThat(sessions.latest().status().getInterruptedFetchAttempts()).isEqualTo(budget);
        assertThat(sessions.latest().status().getUrlsQueued()).isEqualTo(tasks.size());
        assertThat(sessions.latest().status().isResumable()).isFalse();
        assertThat(sessions.latest().status().isExportPending()).isTrue();
        assertThat(sessions.pendingExportRunId()).contains(id);
        assertThat(sessions.refill(id, Set.of(), Set.of(), 128)).containsExactlyElementsOf(tasks);
        assertThatThrownBy(() -> sessions.resume(id)).isInstanceOf(IllegalStateException.class);
        sessions.markExportComplete(id);
        assertThat(sessions.pendingExportRunId()).isEmpty();
    }

    @Test
    void storesUniqueDiscoveryInOrderAcrossBatchesAndRetainsExactQueueCounts() throws InterruptedException {
        Task seed = new Task("https://batched.hust.edu.vn/start", 0, 0);
        List<Task> links = IntStream.range(0, 501)
                .mapToObj(i -> new Task("https://batched.hust.edu.vn/task/" + i, 1, 0)).toList();
        DomainPolicy policy = new DomainPolicy(Set.of(), Set.of(), 5, 0.2);
        Settings settings = new Settings(List.of(seed.url()), 500, 1, 1,
                "hust.edu.vn", false, 0L, 5_000, "BatchTest", policy);
        String id = sessions.create(settings, Set.of(seed.host()));
        assertThat(sessions.reserveFetch(id, seed, 0L)).isEqualTo(499L);
        List<Task> discovered = new ArrayList<>(links);
        discovered.addFirst(seed);
        discovered.addLast(links.getFirst());
        List<WireCommand> initial = commands.capture(() -> assertThat(
                sessions.settle(id, seed, new Result(DomainOutcome.HTML_UNASSESSED, 200,
                        discovered, Set.of(seed.host()), 0L, null), policy, null, null).queued())
                .containsExactlyElementsOf(links));
        assertThat(initial).filteredOn(command -> command.collection().equals("crawl_urls"))
                .extracting(WireCommand::name).containsExactly("findAndModify", "find", "find", "insert", "insert");
        assertThat(initial).filteredOn(command -> command.collection().equals("crawl_runs"))
                .extracting(WireCommand::name).containsExactly("findAndModify");
        assertThat(initial).filteredOn(command -> command.collection().equals("crawler_domains"))
                .extracting(WireCommand::name).containsExactly("update");
        assertThat(initial).noneMatch(command -> command.collection().equals("crawler_domain_run_quality"));
        assertThat(sessions.latest().status().getUrlsDiscovered()).isEqualTo(502);
        assertThat(sessions.latest().status().getUrlsQueued()).isEqualTo(501);

        Task denied = links.getFirst();
        assertThat(sessions.settle(id, denied, new Result(DomainOutcome.ROBOTS_DENIED, null,
                List.of(), Set.of(), 0L, null), policy, null, null).queued()).isEmpty();
        assertThat(sessions.latest().status().getPageFetchAttempts()).isOne();
        assertThat(sessions.latest().status().getUrlsSkippedRobots()).isOne();
        assertThat(sessions.latest().status().getUrlsQueued()).isEqualTo(500);

        Task next = links.get(1);
        assertThat(sessions.reserveFetch(id, next, 0L)).isEqualTo(498L);
        List<WireCommand> duplicates = commands.capture(() -> assertThat(
                sessions.settle(id, next, new Result(DomainOutcome.HTML_UNASSESSED, 200,
                        links.subList(0, 300), Set.of(seed.host()), 0L, null), policy, null, null).queued())
                .isEmpty());
        assertThat(duplicates).filteredOn(command -> command.collection().equals("crawl_urls"))
                .extracting(WireCommand::name).containsExactly("findAndModify", "find");
        assertThat(duplicates).filteredOn(command -> command.collection().equals("crawl_runs"))
                .extracting(WireCommand::name).containsExactly("update");
        assertThat(sessions.latest().status().getUrlsDiscovered()).isEqualTo(502);
        assertThat(sessions.latest().status().getUrlsQueued()).isEqualTo(499);

        assertThat(sessions.refill(id, Set.of(), Set.of(), 1)).containsExactly(links.get(2));
        sessions.finish(id, CrawlState.COMPLETED);
        sessions.markExportComplete(id);
    }

    @Test
    void respectsWindowAndCommandSizeForLongHighFanout() {
        Task seed = new Task("https://fanout.hust.edu.vn/start", 0, 0);
        String prefix = "https://fanout.hust.edu.vn/" + "path/".repeat(600);
        List<Task> links = IntStream.range(0, 1_400)
                .mapToObj(i -> new Task(prefix + i, 1, 0)).toList();
        DomainPolicy policy = new DomainPolicy(Set.of(), Set.of(), 5, 0.2);
        Settings settings = new Settings(List.of(seed.url()), 500, 1, 1,
                "hust.edu.vn", false, 0L, 5_000, "ByteBatchTest", policy);
        String id = sessions.create(settings, Set.of(seed.host()));
        sessions.reserveFetch(id, seed, 0L);

        List<WireCommand> inserts = commands.capture(() -> sessions.settle(id, seed,
                new Result(DomainOutcome.HTML_UNASSESSED, 200, links, Set.of(), 0L, null), policy, null, null, 1));
        assertThat(inserts).filteredOn(command -> command.name().equals("insert")
                && command.collection().equals("crawl_urls")).hasSizeGreaterThan(3);
        assertThat(sessions.latest().status().getUrlsQueued()).isEqualTo(1_400L);
        List<Task> window = sessions.refill(id, Set.of(), Set.of(), 5_000);
        assertThat(window).containsExactlyElementsOf(links.subList(0, 1_024));
        Set<String> resident = new HashSet<>();
        window.forEach(task -> resident.add(task.url()));
        assertThat(sessions.refill(id, resident, Set.of(), 32)).containsExactlyElementsOf(links.subList(1_024, 1_056));
        assertThat(sessions.refill(id, resident, Set.of(seed.host()), 32)).isEmpty();
        sessions.finish(id, CrawlState.STOPPED);
    }

    @Test
    void improvesDepthWhileTaskIsFetchingAndReopensCompletedPagesWhenShallower() {
        Task seed = new Task("https://depth.hust.edu.vn/start", 0, 0);
        Task deep = new Task("https://depth.hust.edu.vn/deep", 3, 0);
        Task done = new Task("https://depth.hust.edu.vn/done", 3, 0);
        Task shortcut = new Task("https://depth.hust.edu.vn/shortcut", 1, 0);
        Task child = new Task("https://depth.hust.edu.vn/child", 4, 0);
        DomainPolicy policy = new DomainPolicy(Set.of(), Set.of(), 5, 0.2);
        Settings settings = new Settings(List.of(seed.url()), 20, 3, 1,
                "hust.edu.vn", false, 0L, 5_000, "DepthTest", policy);
        String id = sessions.create(settings, Set.of(seed.host()));
        var page = DomainOutcome.HTML_UNASSESSED;
        sessions.reserveFetch(id, seed, 0L);
        sessions.settle(id, seed, new Result(page, 200, List.of(deep, done, shortcut), Set.of(), 0L, null),
                policy, null, null, 3);
        sessions.reserveFetch(id, done, 0L);
        sessions.settle(id, done, new Result(page, 200, List.of(child), Set.of(), 0L, null), policy, null, null, 3);
        sessions.reserveFetch(id, deep, 0L);
        sessions.reserveFetch(id, shortcut, 0L);
        Task shallowDone = new Task(done.url(), 2, 0);
        Task shallowDeep = new Task(deep.url(), 2, 0);
        sessions.settle(id, shortcut, new Result(page, 200, List.of(shallowDeep, shallowDone), Set.of(), 0L, null),
                policy, null, null, 3);

        assertThat(sessions.currentTask(id, done)).isEqualTo(shallowDone);
        sessions.settle(id, deep, new Result(page, 200, List.of(child), Set.of(), 0L, null), policy, null, null, 3);
        assertThat(sessions.refill(id, Set.of(), Set.of(), 10))
                .containsExactly(shallowDone, new Task(child.url(), 3, 0));
        assertThat(sessions.latest().status().getUrlsDiscovered()).isEqualTo(5L);
        assertThat(sessions.latest().status().getUrlsQueued()).isEqualTo(2L);
        sessions.finish(id, CrawlState.STOPPED);
    }

    @Test
    void keepsServerDeadlineAcrossSeveralFreshRunsWithoutCarryingPenalty() {
        Task task = new Task("https://carryover.hust.edu.vn/start", 0, 0);
        DomainPolicy policy = new DomainPolicy(Set.of(), Set.of(), 5, 0.2);
        Settings settings = new Settings(List.of(task.url()), 3, 3, 1,
                "hust.edu.vn", false, 0L, 5_000, "CooldownCarryoverTest", policy);
        String first = sessions.create(settings, Set.of(task.host()));
        long deadline = System.currentTimeMillis() + 60_000;
        sessions.saveHostCooldown(first, task.host(), deadline, new HostPacing(2, 1));
        sessions.finish(first, CrawlState.STOPPED);
        String second = sessions.create(settings, Set.of(task.host()));
        sessions.finish(second, CrawlState.STOPPED);
        String third = sessions.create(settings, Set.of(task.host()));

        assertThat(sessions.readHostState(third, task.host()))
                .isEqualTo(new HostPacing.Checkpoint(deadline, HostPacing.NORMAL));
        sessions.finish(third, CrawlState.STOPPED);
    }

    @Test
    void exportsAStopThatArrivesAfterTheLastPageSettles() {
        Task task = new Task("https://latestop.hust.edu.vn/only-page", 0, 0);
        DomainPolicy policy = new DomainPolicy(Set.of(), Set.of(), 5, 0.2);
        Settings settings = new Settings(List.of(task.url()), 10, 3, 1,
                "hust.edu.vn", false, 0L, 5_000, "LateStopTest", policy);
        String id = sessions.create(settings, Set.of(task.host()));
        sessions.reserveFetch(id, task, 0L);
        sessions.stopping(id);
        sessions.settle(id, task, new Result(DomainOutcome.HTML_UNASSESSED, 200, List.of(), Set.of(), 0L, null),
                policy, null, null, 3);

        assertThat(sessions.finish(id, CrawlState.STOPPED)).isEqualTo(CrawlState.COMPLETED);
        assertThat(sessions.latest().status().isExportPending()).isTrue();
        sessions.markExportComplete(id);
    }

    @Test
    void exportsAnExhaustedFailedRunWithoutMaskingItsFailure() {
        Task task = new Task("https://exhausted.hust.edu.vn/failed", 0, 0);
        DomainPolicy policy = new DomainPolicy(Set.of(), Set.of(), 5, 0.2);
        Settings settings = new Settings(List.of(task.url()), 1, 3, 1,
                "hust.edu.vn", false, 0L, 5_000, "ExhaustedFailureTest", policy);
        String id = sessions.create(settings, Set.of(task.host()));
        assertThat(sessions.reserveFetch(id, task, 0L)).isZero();

        assertThat(sessions.finish(id, CrawlState.FAILED)).isEqualTo(CrawlState.FAILED);
        assertThat(sessions.latest().status().isResumable()).isFalse();
        assertThat(sessions.pendingExportRunId()).contains(id);
        sessions.markExportComplete(id);
    }

    private DomainOutcome storePage(RawCrawledPage page) {
        return documents.saveOrUpdateFromCrawl(page) == null
                ? DomainOutcome.LOW_VALUE_HTML : DomainOutcome.USEFUL_HTML;
    }

    record WireCommand(String name, String collection) { }

    static final class CheckpointCommands implements CommandListener {
        private final ThreadLocal<List<WireCommand>> active = new ThreadLocal<>();

        @Override
        public void commandStarted(CommandStartedEvent event) {
            List<WireCommand> captured = active.get();
            if (captured != null) {
                var target = event.getCommand().get(event.getCommandName().equals("getMore")
                        ? "collection" : event.getCommandName());
                if (target != null && target.isString()) {
                    captured.add(new WireCommand(event.getCommandName(), target.asString().getValue()));
                }
            }
        }

        List<WireCommand> capture(Runnable operation) {
            List<WireCommand> captured = new ArrayList<>();
            active.set(captured);
            try {
                operation.run();
                return captured;
            } finally {
                active.remove();
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class MeasurementConfig {
        @Bean
        CheckpointCommands checkpointCommands() {
            return new CheckpointCommands();
        }

        @Bean
        MongoClientSettingsBuilderCustomizer measureCheckpointCommands(CheckpointCommands commands) {
            return builder -> builder.addCommandListener(commands);
        }
    }
}
