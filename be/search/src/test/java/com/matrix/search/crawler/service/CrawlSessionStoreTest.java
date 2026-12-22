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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "spring.datasource.url=jdbc:sqlite:file:crawl-recovery-tests?mode=memory&cache=shared")
class CrawlSessionStoreTest {

    @Autowired
    private CrawlSessionStore sessions;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private DomainInventory inventory;
    @Autowired
    private PlatformTransactionManager manager;
    @Autowired
    private DocumentService documents;
    @Autowired
    private WebDocumentRepository repository;

    @Test
    void preservesRetryCooldownAndReplaysOnlyUnsettledTasks() throws InterruptedException {
        Task limited = new Task("https://hust.edu.vn/recovery-limited", 0, 0);
        Task interrupted = new Task("https://news.hust.edu.vn/recovery-page", 0, 0);
        Task found = new Task("https://library.hust.edu.vn/recovery-link", 2, 1);
        DomainPolicy policy = new DomainPolicy(Set.of(), Set.of("blocked.hust.edu.vn"), 3, 0.4);
        Settings settings = new Settings(List.of(limited.url(), interrupted.url()), 2, 3, 2,
                "hust.edu.vn", true, 300L, 5_000, "RecoveryTest", policy);
        String id = sessions.create(settings, Set.of(limited.host(), interrupted.host()));

        long retryAt = System.currentTimeMillis() + 60_000;
        assertThat(sessions.reserveFetch(id, limited, 0L)).isEqualTo(1);
        assertThat(sessions.reserveFetch(id, interrupted, 0L)).isZero();
        assertThat(sessions.settle(id, limited, new Result(DomainOutcome.RATE_LIMITED, 429,
                List.of(), Set.of(), retryAt, null), policy, this::storePage))
                .containsExactly(new Task(limited.url(), limited.host(), 0, 0, true));

        CrawlSessionStore recovered = new CrawlSessionStore(jdbc, inventory, manager);
        recovered.initialize();
        var last = recovered.latest();
        assertThat(last.id()).isEqualTo(id);
        assertThat(last.settings()).isEqualTo(settings);
        assertThat(last.status().getState()).isEqualTo(CrawlState.STOPPED);
        assertThat(last.status().isResumable()).isTrue();
        assertThat(last.status().getPageFetchAttempts()).isEqualTo(1);
        assertThat(last.status().getPageRequestsBackedOff()).isEqualTo(1);
        assertThat(last.status().getUrlsQueued()).isEqualTo(2);

        HostFrontier frontier = new HostFrontier();
        recovered.loadFrontier(id, frontier);
        // The retry has priority but its saved cooldown still blocks this host.
        assertThat(frontier.take()).isEqualTo(interrupted);
        frontier.finishTaking();
        frontier.complete(interrupted);

        recovered.resume(id);
        assertThat(recovered.reserveFetch(id, interrupted, 0L)).isZero();
        RawCrawledPage page = RawCrawledPage.builder().url(interrupted.url()).subdomain(interrupted.host())
                .httpStatus(200).rawHtml("<html><article>SQLite recovery regression test.</article></html>")
                .crawledAt(Instant.now()).build();
        Result fetched = new Result(DomainOutcome.HTML_UNASSESSED, 200, List.of(found),
                Set.of(found.host()), 0L, page);
        assertThatThrownBy(() -> recovered.settle(id, interrupted, fetched, policy, raw -> {
            storePage(raw);
            throw new IllegalStateException("Simulated failure after document save");
        })).hasMessage("Simulated failure after document save");
        assertThat(repository.findByUrl(interrupted.url())).isEmpty();
        assertThat(recovered.latest().status().getUrlsDiscovered()).isEqualTo(2);

        recovered.recordPersistenceFailure(id);
        recovered.finish(id, CrawlState.FAILED);
        assertThat(recovered.latest().status().isResumable()).isTrue();
        assertThat(recovered.latest().status().getPagesFailedPersistence()).isEqualTo(1);
        recovered.resume(id);
        recovered.reserveFetch(id, interrupted, 0L);
        assertThat(recovered.settle(id, interrupted, fetched, policy, this::storePage)).containsExactly(found);
        assertThat(repository.findByUrl(interrupted.url())).isPresent();
        assertThat(recovered.latest().status().getPagesStored()).isEqualTo(1);
        assertThat(recovered.latest().status().getUrlsDiscovered()).isEqualTo(3);

        recovered.finish(id, CrawlState.STOPPED);
        assertThat(recovered.latest().status().isResumable()).isFalse();
        HostFrontier saved = new HostFrontier();
        recovered.loadFrontier(id, saved);
        assertThat(saved.take()).isEqualTo(found);
        saved.finishTaking();
        saved.complete(found);
    }

    private DomainOutcome storePage(RawCrawledPage page) {
        return documents.saveOrUpdateFromCrawl(page) == null
                ? DomainOutcome.LOW_VALUE_HTML : DomainOutcome.USEFUL_HTML;
    }
}
