package com.matrix.search.crawler.service;

import com.matrix.search.crawler.domain.DomainInventory;
import com.matrix.search.crawler.domain.DomainOutcome;
import com.matrix.search.crawler.domain.DomainPolicy;
import com.matrix.search.crawler.dto.CrawlStatusResponse;
import com.matrix.search.crawler.dto.RawCrawledPage;
import com.matrix.search.crawler.model.CrawlState;
import com.matrix.search.crawler.service.HostFrontier.Task;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

@Repository
@DependsOn("sqliteOwnerLock")
public class CrawlSessionStore {

    record Settings(List<String> seeds, int maxPages, int maxDepth, int threads, String domainSuffix,
                    boolean respectRobotsTxt, long delayMs, int timeoutMs, String userAgent,
                    DomainPolicy policy) { }

    record Session(String id, Settings settings, CrawlStatusResponse status) { }

    record Result(DomainOutcome outcome, Integer httpStatus, List<Task> discovered,
                  Set<String> discoveredHosts, long retryAt, RawCrawledPage page) { }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final DomainInventory inventory;

    public CrawlSessionStore(JdbcTemplate jdbc, DomainInventory inventory, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
        this.inventory = inventory;
    }

    @PostConstruct
    void initialize() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS crawl_runs (
                    run_number INTEGER PRIMARY KEY,
                    run_id TEXT NOT NULL UNIQUE,
                    state TEXT NOT NULL,
                    started_at INTEGER NOT NULL,
                    finished_at INTEGER,
                    seeds TEXT NOT NULL,
                    max_pages INTEGER NOT NULL,
                    max_depth INTEGER NOT NULL,
                    threads INTEGER NOT NULL,
                    domain_suffix TEXT NOT NULL,
                    respect_robots INTEGER NOT NULL,
                    delay_ms INTEGER NOT NULL,
                    timeout_ms INTEGER NOT NULL,
                    user_agent TEXT NOT NULL,
                    allowed_hosts TEXT NOT NULL,
                    blocked_hosts TEXT NOT NULL,
                    minimum_quality_samples INTEGER NOT NULL,
                    minimum_useful_ratio REAL NOT NULL,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    crawled INTEGER NOT NULL DEFAULT 0,
                    failed INTEGER NOT NULL DEFAULT 0,
                    backed_off INTEGER NOT NULL DEFAULT 0,
                    stored INTEGER NOT NULL DEFAULT 0,
                    content_skipped INTEGER NOT NULL DEFAULT 0,
                    persistence_failed INTEGER NOT NULL DEFAULT 0,
                    discovered INTEGER NOT NULL DEFAULT 0,
                    robots_skipped INTEGER NOT NULL DEFAULT 0,
                    unsuitable_skipped INTEGER NOT NULL DEFAULT 0
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS crawl_urls (
                    sequence INTEGER PRIMARY KEY,
                    run_id TEXT NOT NULL REFERENCES crawl_runs (run_id),
                    url TEXT NOT NULL,
                    host TEXT NOT NULL,
                    depth INTEGER NOT NULL,
                    redirects INTEGER NOT NULL,
                    retried INTEGER NOT NULL,
                    state TEXT NOT NULL,
                    UNIQUE (run_id, url)
                )
                """);
        jdbc.execute("""
                CREATE INDEX IF NOT EXISTS crawl_urls_queue
                ON crawl_urls (run_id, state, retried DESC, sequence)
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS crawl_host_cooldowns (
                    run_id TEXT NOT NULL REFERENCES crawl_runs (run_id),
                    host TEXT NOT NULL,
                    ready_at INTEGER NOT NULL,
                    PRIMARY KEY (run_id, host)
                )
                """);
        transactions.executeWithoutResult(status -> {
            jdbc.queryForList("SELECT run_id FROM crawl_runs WHERE state IN ('RUNNING', 'STOPPING')", String.class)
                    .forEach(id -> finalizeRun(id, CrawlState.STOPPED));
        });
    }

    String create(Settings settings, Set<String> discoveredHosts) {
        return transactions.execute(status -> {
            Session previous = latest();
            if (previous != null && previous.status().getState() != CrawlState.COMPLETED) {
                inventory.finishRun(previous.id());
            }
            String id = UUID.randomUUID().toString();
            jdbc.update("""
                    INSERT INTO crawl_runs (run_id, state, started_at, seeds, max_pages, max_depth,
                        threads, domain_suffix, respect_robots, delay_ms, timeout_ms, user_agent,
                        allowed_hosts, blocked_hosts, minimum_quality_samples, minimum_useful_ratio)
                    VALUES (?, 'RUNNING', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, id, System.currentTimeMillis(), String.join("\n", settings.seeds()),
                    settings.maxPages(), settings.maxDepth(), settings.threads(), settings.domainSuffix(),
                    settings.respectRobotsTxt(), settings.delayMs(), settings.timeoutMs(), settings.userAgent(),
                    String.join("\n", settings.policy().allowedHosts()),
                    String.join("\n", settings.policy().blockedHosts()),
                    settings.policy().minimumQualitySamples(), settings.policy().minimumUsefulRatio());
            discoveredHosts.forEach(inventory::discover);
            int inserted = 0;
            for (String seed : settings.seeds()) {
                inserted += insertTask(id, new Task(seed, 0, 0));
            }
            jdbc.update("UPDATE crawl_runs SET discovered = ? WHERE run_id = ?", inserted, id);
            return id;
        });
    }

    Session latest() {
        return jdbc.query("""
                SELECT crawl_runs.*,
                    (SELECT COUNT(*) FROM crawl_urls
                     WHERE crawl_urls.run_id = crawl_runs.run_id AND crawl_urls.state = 'QUEUED') AS queued
                FROM crawl_runs ORDER BY run_number DESC LIMIT 1
                """, this::mapSession).stream().findFirst().orElse(null);
    }

    void resume(String id) {
        int changed = jdbc.update("""
                UPDATE crawl_runs SET state = 'RUNNING', finished_at = NULL
                WHERE run_id = ? AND state IN ('STOPPED', 'FAILED')
                """, id);
        if (changed != 1) {
            throw new IllegalStateException("No crawl session is available to resume.");
        }
    }

    void stopping(String id) {
        jdbc.update("UPDATE crawl_runs SET state = 'STOPPING' WHERE run_id = ? AND state = 'RUNNING'", id);
    }

    void finish(String id, CrawlState state) {
        transactions.executeWithoutResult(status -> finalizeRun(id, state));
    }

    private void finalizeRun(String id, CrawlState state) {
        int replay = jdbc.update("UPDATE crawl_urls SET state = 'QUEUED' WHERE run_id = ? AND state = 'FETCHING'", id);
        jdbc.update("""
                UPDATE crawl_runs SET state = ?, finished_at = ?, attempts = attempts - ?
                WHERE run_id = ?
                """, state.name(), System.currentTimeMillis(), replay, id);
        if (state == CrawlState.COMPLETED) {
            inventory.finishRun(id);
        }
    }

    void loadFrontier(String id, HostFrontier frontier) {
        jdbc.query("""
                SELECT url, host, depth, redirects, retried FROM crawl_urls
                WHERE run_id = ? AND state = 'QUEUED' ORDER BY retried DESC, sequence
                """, row -> {
            frontier.offer(new Task(row.getString("url"), row.getString("host"), row.getInt("depth"),
                    row.getInt("redirects"), row.getBoolean("retried")));
        }, id);
        jdbc.query("""
                SELECT host, ready_at FROM crawl_host_cooldowns WHERE run_id = ? AND ready_at > ?
                """, row -> {
            frontier.restoreCooldown(row.getString("host"), row.getLong("ready_at"));
        }, id, System.currentTimeMillis());
    }

    // The reservation and cooldown must be durable before a request leaves the process.
    long reserveFetch(String id, Task task, long readyAt) {
        Long remaining = transactions.execute(status -> {
            if (jdbc.update("""
                    UPDATE crawl_runs SET attempts = attempts + 1
                    WHERE run_id = ? AND state = 'RUNNING' AND attempts < max_pages
                    """, id) == 0) {
                return -1L;
            }
            if (jdbc.update("""
                    UPDATE crawl_urls SET state = 'FETCHING' WHERE run_id = ? AND url = ? AND state = 'QUEUED'
                    """, id, task.url()) != 1) {
                throw new IllegalStateException("Crawl task is no longer queued: " + task.url());
            }
            saveCooldown(id, task.host(), readyAt);
            return jdbc.queryForObject("SELECT max_pages - attempts FROM crawl_runs WHERE run_id = ?", Long.class, id);
        });
        return Objects.requireNonNull(remaining);
    }

    // A task, its counters, retry, newly discovered URLs, and quality evidence settle together.
    List<Task> settle(String id, Task task, Result result, DomainPolicy policy,
                      Function<RawCrawledPage, DomainOutcome> publish) {
        return transactions.execute(status -> {
            DomainOutcome outcome = result.page() == null ? result.outcome() : publish.apply(result.page());
            boolean retry = outcome == DomainOutcome.RATE_LIMITED && !task.retriedAfterBackoff();
            String nextState = retry ? "QUEUED" : "DONE";
            if (jdbc.update("""
                    UPDATE crawl_urls SET state = ?, retried = CASE WHEN ? THEN 1 ELSE retried END
                    WHERE run_id = ? AND url = ? AND state IN ('QUEUED', 'FETCHING')
                    """, nextState, retry, id, task.url()) != 1) {
                throw new IllegalStateException("Crawl task is no longer active: " + task.url());
            }

            List<Task> queued = new ArrayList<>();
            if (retry) {
                queued.add(new Task(task.url(), task.host(), task.depth(), task.redirects(), true));
            }
            if (outcome == DomainOutcome.RATE_LIMITED) {
                saveCooldown(id, task.host(), result.retryAt());
            }
            result.discoveredHosts().forEach(inventory::discover);
            int discovered = 0;
            for (Task link : result.discovered()) {
                if (insertTask(id, link) == 1) {
                    discovered++;
                    queued.add(link);
                }
            }
            if (outcome != null) {
                inventory.record(id, task.host(), outcome, result.httpStatus(), policy);
            }
            boolean crawled = outcome == DomainOutcome.USEFUL_HTML || outcome == DomainOutcome.LOW_VALUE_HTML
                    || outcome == DomainOutcome.HTML_UNASSESSED;
            boolean robotsSkipped = switch (outcome) {
                case ROBOTS_DENIED, ROBOTS_NETWORK_ERROR, ROBOTS_RATE_LIMITED, ROBOTS_HTTP_ERROR,
                     ROBOTS_REDIRECT_REJECTED -> true;
                case null, default -> false;
            };
            boolean failed = !crawled && !robotsSkipped && outcome != null && outcome != DomainOutcome.REDIRECT;
            jdbc.update("""
                    UPDATE crawl_runs SET crawled = crawled + ?, failed = failed + ?,
                        backed_off = backed_off + ?, stored = stored + ?, content_skipped = content_skipped + ?,
                        discovered = discovered + ?, robots_skipped = robots_skipped + ?,
                        unsuitable_skipped = unsuitable_skipped + ?
                    WHERE run_id = ?
                    """, crawled, failed, outcome == DomainOutcome.RATE_LIMITED, outcome == DomainOutcome.USEFUL_HTML,
                    outcome == DomainOutcome.LOW_VALUE_HTML, discovered,
                    robotsSkipped, outcome == null, id);
            return queued;
        });
    }

    void recordPersistenceFailure(String id) {
        jdbc.update("UPDATE crawl_runs SET persistence_failed = persistence_failed + 1 WHERE run_id = ?", id);
    }

    private int insertTask(String id, Task task) {
        return jdbc.update("""
                INSERT INTO crawl_urls (run_id, url, host, depth, redirects, retried, state)
                VALUES (?, ?, ?, ?, ?, ?, 'QUEUED')
                ON CONFLICT (run_id, url) DO NOTHING
                """, id, task.url(), task.host(), task.depth(), task.redirects(), task.retriedAfterBackoff());
    }

    private void saveCooldown(String id, String host, long readyAt) {
        jdbc.update("""
                INSERT INTO crawl_host_cooldowns (run_id, host, ready_at) VALUES (?, ?, ?)
                ON CONFLICT (run_id, host) DO UPDATE SET ready_at = MAX(ready_at, excluded.ready_at)
                """, id, host, readyAt);
    }

    private Session mapSession(ResultSet row, int rowNumber) throws SQLException {
        String id = row.getString("run_id");
        DomainPolicy policy = new DomainPolicy(Set.copyOf(decode(row.getString("allowed_hosts"))),
                Set.copyOf(decode(row.getString("blocked_hosts"))), row.getInt("minimum_quality_samples"),
                row.getDouble("minimum_useful_ratio"));
        Settings settings = new Settings(decode(row.getString("seeds")), row.getInt("max_pages"),
                row.getInt("max_depth"), row.getInt("threads"), row.getString("domain_suffix"),
                row.getBoolean("respect_robots"), row.getLong("delay_ms"), row.getInt("timeout_ms"),
                row.getString("user_agent"), policy);
        CrawlState state = CrawlState.valueOf(row.getString("state"));
        long finishedAt = row.getLong("finished_at");
        Instant finished = row.wasNull() ? null : Instant.ofEpochMilli(finishedAt);
        long attempts = row.getLong("attempts");
        long queued = row.getLong("queued");
        CrawlStatusResponse snapshot = CrawlStatusResponse.builder()
                .runId(id)
                .state(state)
                .resumable((state == CrawlState.STOPPED || state == CrawlState.FAILED)
                        && queued > 0 && attempts < settings.maxPages())
                .startedAt(Instant.ofEpochMilli(row.getLong("started_at")))
                .finishedAt(finished)
                .seedUrls(settings.seeds())
                .allowedHosts(policy.allowedHosts().stream().sorted().toList())
                .blockedHosts(policy.blockedHosts().stream().sorted().toList())
                .maxPages(settings.maxPages())
                .maxDepth(settings.maxDepth())
                .threads(settings.threads())
                .pageFetchAttempts(attempts)
                .pagesCrawled(row.getLong("crawled"))
                .pagesFailed(row.getLong("failed"))
                .pageRequestsBackedOff(row.getLong("backed_off"))
                .pagesStored(row.getLong("stored"))
                .pagesSkippedContent(row.getLong("content_skipped"))
                .pagesFailedPersistence(row.getLong("persistence_failed"))
                .urlsDiscovered(row.getLong("discovered"))
                .urlsSkippedRobots(row.getLong("robots_skipped"))
                .urlsSkippedUnsuitable(row.getLong("unsuitable_skipped"))
                .urlsQueued(queued)
                .build();
        return new Session(id, settings, snapshot);
    }

    private static List<String> decode(String encoded) {
        return encoded.isEmpty() ? List.of() : List.of(encoded.split("\n"));
    }
}
