package com.matrix.search.crawler.domain;

import com.matrix.search.crawler.filter.UrlFilter;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Stores discovery, fetch results, and content assessments independently of the search index. */
@Component
@DependsOnDatabaseInitialization
public class DomainInventory {

    private final JdbcTemplate jdbc;
    private final UrlFilter urlFilter;
    private final TransactionTemplate transaction;

    public DomainInventory(JdbcTemplate jdbc, UrlFilter urlFilter, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.urlFilter = urlFilter;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    @PostConstruct
    void initialize() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS crawler_domains (
                    host TEXT PRIMARY KEY,
                    first_discovered_at TEXT NOT NULL,
                    last_checked_at TEXT,
                    last_outcome TEXT,
                    last_http_status INTEGER,
                    availability TEXT NOT NULL DEFAULT 'UNKNOWN',
                    last_availability_at TEXT,
                    last_successful_fetch_at TEXT,
                    suitability TEXT NOT NULL DEFAULT 'UNKNOWN',
                    suitability_checked_at TEXT,
                    quality_sample_count INTEGER,
                    useful_sample_count INTEGER
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS crawler_domain_outcomes (
                    host TEXT NOT NULL REFERENCES crawler_domains(host),
                    outcome TEXT NOT NULL,
                    count INTEGER NOT NULL,
                    PRIMARY KEY (host, outcome)
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS crawler_domain_run_quality (
                    run_id TEXT NOT NULL,
                    host TEXT NOT NULL REFERENCES crawler_domains(host),
                    sample_count INTEGER NOT NULL,
                    useful_count INTEGER NOT NULL,
                    unsuitable INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (run_id, host)
                )
                """);
    }

    public void discover(String host) {
        discover(normalize(host), Instant.now().toString());
    }

    private void discover(String host, String timestamp) {
        jdbc.update("""
                INSERT INTO crawler_domains(host, first_discovered_at) VALUES (?, ?)
                ON CONFLICT(host) DO NOTHING
                """, host, timestamp);
    }

    public boolean isUnsuitable(String runId, String host) {
        List<Boolean> result = jdbc.query("""
                SELECT unsuitable FROM crawler_domain_run_quality WHERE run_id = ? AND host = ?
                """, (rs, row) -> rs.getBoolean(1), runId, normalize(host));
        return !result.isEmpty() && result.getFirst();
    }

    /**
     * Records one settled URL and returns whether its host should stop receiving requests this run.
     * Joins the frontier transaction when called as part of settling a durable URL.
     */
    public boolean record(String runId, String host, DomainOutcome outcome, Integer httpStatus, DomainPolicy policy) {
        String normalizedHost = normalize(host);
        return Boolean.TRUE.equals(transaction.execute(status -> {
            String now = Instant.now().toString();
            discover(normalizedHost, now);
            Availability availability = availabilityOf(outcome);
            boolean success = httpStatus != null && httpStatus >= 200 && httpStatus < 300
                    && outcome != DomainOutcome.ROBOTS_DENIED && outcome != DomainOutcome.ROBOTS_HTTP_ERROR;
            jdbc.update("""
                    UPDATE crawler_domains
                    SET last_checked_at = ?, last_outcome = ?, last_http_status = ?,
                        availability = COALESCE(?, availability),
                        last_availability_at = COALESCE(?, last_availability_at),
                        last_successful_fetch_at = COALESCE(?, last_successful_fetch_at)
                    WHERE host = ?
                    """, now, outcome.name(), httpStatus, availability == null ? null : availability.name(),
                    availability == null ? null : now, success ? now : null, normalizedHost);
            jdbc.update("""
                    INSERT INTO crawler_domain_outcomes(host, outcome, count) VALUES (?, ?, 1)
                    ON CONFLICT(host, outcome) DO UPDATE SET count = count + 1
                    """, normalizedHost, outcome.name());
            return switch (outcome) {
                case USEFUL_HTML, LOW_VALUE_HTML ->
                        recordQuality(runId, normalizedHost, outcome == DomainOutcome.USEFUL_HTML, policy, now);
                default -> isUnsuitable(runId, normalizedHost);
            };
        }));
    }

    private boolean recordQuality(String runId, String host, boolean useful, DomainPolicy policy, String timestamp) {
        QualitySample sample = jdbc.queryForObject("""
                INSERT INTO crawler_domain_run_quality(run_id, host, sample_count, useful_count)
                VALUES (?, ?, 1, ?)
                ON CONFLICT(run_id, host) DO UPDATE
                SET sample_count = sample_count + 1, useful_count = useful_count + excluded.useful_count
                RETURNING sample_count, useful_count, unsuitable
                """, (rs, row) -> new QualitySample(rs.getLong(1), rs.getLong(2), rs.getBoolean(3)),
                runId, host, useful ? 1 : 0);
        if (sample.samples() < policy.minimumQualitySamples()) {
            return false;
        }
        boolean unsuitable = sample.unsuitable()
                || (double) sample.useful() / sample.samples() < policy.minimumUsefulRatio();
        if (unsuitable && !sample.unsuitable()) {
            jdbc.update("UPDATE crawler_domain_run_quality SET unsuitable = 1 WHERE run_id = ? AND host = ?",
                    runId, host);
        }
        jdbc.update("""
                UPDATE crawler_domains
                SET suitability = ?, suitability_checked_at = ?, quality_sample_count = ?, useful_sample_count = ?
                WHERE host = ?
                """, unsuitable ? Suitability.UNSUITABLE.name() : Suitability.SUITABLE.name(),
                timestamp, sample.samples(), sample.useful(), host);
        return unsuitable;
    }

    /** Drops working samples after the crawl can no longer be resumed. */
    public void finishRun(String runId) {
        jdbc.update("DELETE FROM crawler_domain_run_quality WHERE run_id = ?", runId);
    }

    public List<DomainSnapshot> list() {
        return Objects.requireNonNull(transaction.execute(status -> {
            Map<String, Map<DomainOutcome, Long>> counts = new HashMap<>();
            jdbc.query("SELECT host, outcome, count FROM crawler_domain_outcomes", rs -> {
                Map<DomainOutcome, Long> hostCounts = counts.computeIfAbsent(rs.getString("host"),
                        key -> new EnumMap<>(DomainOutcome.class));
                hostCounts.put(DomainOutcome.valueOf(rs.getString("outcome")), rs.getLong("count"));
            });
            return jdbc.query("""
                    WITH history AS (
                        SELECT lower(trim(subdomain)) AS host, min(crawled_at) AS first_stored_at,
                               max(crawled_at) AS last_stored_at
                        FROM web_documents
                        GROUP BY lower(trim(subdomain))
                    ), hosts AS (
                        SELECT host FROM crawler_domains UNION SELECT host FROM history
                    )
                    SELECT hosts.host AS inventory_host, d.*, h.first_stored_at, h.last_stored_at
                    FROM hosts
                    LEFT JOIN crawler_domains d ON d.host = hosts.host
                    LEFT JOIN history h ON h.host = hosts.host
                    ORDER BY hosts.host
                    """, (rs, row) -> snapshot(rs, counts)).stream()
                    .filter(Objects::nonNull)
                    .toList();
        }));
    }

    private DomainSnapshot snapshot(ResultSet rs, Map<String, Map<DomainOutcome, Long>> counts) throws SQLException {
        String host = rs.getString("inventory_host");
        Instant discovered = instant(rs, "first_discovered_at");
        if (discovered == null && !urlFilter.isAllowedHost(host)) {
            return null;
        }
        Instant firstStored = instant(rs, "first_stored_at");
        if (firstStored != null && (discovered == null || firstStored.isBefore(discovered))) {
            discovered = firstStored;
        }
        int status = rs.getInt("last_http_status");
        Integer httpStatus = rs.wasNull() ? null : status;
        return new DomainSnapshot(host, discovered, instant(rs, "last_checked_at"),
                nullableEnum(rs, "last_outcome", DomainOutcome.class), httpStatus,
                Objects.requireNonNullElse(nullableEnum(rs, "availability", Availability.class), Availability.UNKNOWN),
                instant(rs, "last_availability_at"), instant(rs, "last_successful_fetch_at"),
                instant(rs, "last_stored_at"),
                Objects.requireNonNullElse(nullableEnum(rs, "suitability", Suitability.class), Suitability.UNKNOWN),
                instant(rs, "suitability_checked_at"), rs.getLong("quality_sample_count"),
                rs.getLong("useful_sample_count"), Map.copyOf(counts.getOrDefault(host, Map.of())));
    }

    private static Availability availabilityOf(DomainOutcome outcome) {
        return switch (outcome) {
            case ROBOTS_DENIED -> null;
            case NETWORK_ERROR, ROBOTS_NETWORK_ERROR -> Availability.UNREACHABLE;
            case RATE_LIMITED, ROBOTS_RATE_LIMITED -> Availability.RATE_LIMITED;
            case HTTP_ERROR, ROBOTS_HTTP_ERROR -> Availability.HTTP_ERROR;
            default -> Availability.AVAILABLE;
        };
    }

    private static String normalize(String host) {
        return host.toLowerCase(Locale.ROOT);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        String value = rs.getString(column);
        return value == null ? null : Instant.parse(value);
    }

    private static <E extends Enum<E>> E nullableEnum(ResultSet rs, String column, Class<E> type) throws SQLException {
        String value = rs.getString(column);
        return value == null ? null : Enum.valueOf(type, value);
    }

    private record QualitySample(long samples, long useful, boolean unsuitable) {}

    public enum Availability { UNKNOWN, AVAILABLE, HTTP_ERROR, UNREACHABLE, RATE_LIMITED }

    public enum Suitability { UNKNOWN, SUITABLE, UNSUITABLE }

    public record DomainSnapshot(String host, Instant firstDiscoveredAt, Instant lastCheckedAt,
                                 DomainOutcome lastOutcome, Integer lastHttpStatus, Availability availability,
                                 Instant lastAvailabilityAt, Instant lastSuccessfulFetchAt, Instant lastStoredDocumentAt,
                                 Suitability suitability, Instant suitabilityCheckedAt,
                                 long qualitySampleCount, long usefulSampleCount,
                                 Map<DomainOutcome, Long> outcomeCounts) {}
}
