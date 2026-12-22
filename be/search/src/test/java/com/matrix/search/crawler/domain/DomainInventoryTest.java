package com.matrix.search.crawler.domain;

import com.matrix.search.config.CrawlerConfig;
import com.matrix.search.crawler.domain.DomainInventory.Availability;
import com.matrix.search.crawler.domain.DomainInventory.DomainSnapshot;
import com.matrix.search.crawler.domain.DomainInventory.Suitability;
import com.matrix.search.crawler.dto.CrawlStartRequest;
import com.matrix.search.crawler.filter.UrlFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DomainInventoryTest {

    private static final String HOST = "school.hust.edu.vn";
    private static final String RUN = "run-1";

    @TempDir
    Path tempDirectory;

    private CrawlerConfig config;
    private DomainPolicy policy;
    private JdbcTemplate jdbc;
    private DomainInventory inventory;

    @BeforeEach
    void setUp() {
        config = new CrawlerConfig();
        policy = DomainPolicy.resolve(config, CrawlStartRequest.builder().build());
        jdbc = openDatabase();
        jdbc.execute("CREATE TABLE web_documents (subdomain TEXT, crawled_at TEXT)");
        inventory = openInventory(jdbc);
    }

    @Test
    void assessesMeaningfulHtmlOnlyAndRestoresQualityOnRestart() {
        inventory.discover(HOST.toUpperCase(java.util.Locale.ROOT));
        Instant discovered = inventory.list().getFirst().firstDiscoveredAt();
        inventory.discover(HOST);
        for (DomainOutcome outcome : new DomainOutcome[] { DomainOutcome.NETWORK_ERROR, DomainOutcome.RATE_LIMITED,
                DomainOutcome.ROBOTS_DENIED, DomainOutcome.REDIRECT, DomainOutcome.HTML_UNASSESSED }) {
            assertThat(inventory.record(RUN, HOST, outcome, null, policy)).isFalse();
        }
        for (int sample = 0; sample < policy.minimumQualitySamples() - 1; sample++) {
            assertThat(inventory.record(RUN, HOST, DomainOutcome.LOW_VALUE_HTML, 200, policy)).isFalse();
        }
        assertThat(inventory.list().getFirst().suitability()).isEqualTo(Suitability.UNKNOWN);

        DomainInventory restarted = openInventory(openDatabase());
        assertThat(restarted.record(RUN, HOST, DomainOutcome.LOW_VALUE_HTML, 200, policy)).isTrue();
        assertThat(restarted.isUnsuitable(RUN, HOST)).isTrue();
        DomainSnapshot poor = restarted.list().getFirst();
        assertThat(poor.firstDiscoveredAt()).isEqualTo(discovered);
        assertThat(poor.lastSuccessfulFetchAt()).isEqualTo(poor.lastCheckedAt());
        assertThat(poor.availability()).isEqualTo(Availability.AVAILABLE);
        assertThat(poor.suitability()).isEqualTo(Suitability.UNSUITABLE);
        assertThat(poor.qualitySampleCount()).isEqualTo(5);
        assertThat(poor.usefulSampleCount()).isZero();
        assertThat(poor.outcomeCounts()).containsEntry(DomainOutcome.LOW_VALUE_HTML, 5L)
                .containsEntry(DomainOutcome.ROBOTS_DENIED, 1L);

        restarted.finishRun(RUN);
        assertThat(restarted.isUnsuitable(RUN, HOST)).isFalse();
        for (int sample = 0; sample < policy.minimumQualitySamples(); sample++) {
            assertThat(restarted.record("run-2", HOST, DomainOutcome.USEFUL_HTML, 200, policy)).isFalse();
        }
        assertThat(restarted.list().getFirst().suitability()).isEqualTo(Suitability.SUITABLE);
    }

    @Test
    void distinguishesRobotsDenialFromObservedAvailability() {
        inventory.record(RUN, HOST, DomainOutcome.NETWORK_ERROR, null, policy);
        Instant availabilityChecked = inventory.list().getFirst().lastAvailabilityAt();
        inventory.record(RUN, HOST, DomainOutcome.ROBOTS_DENIED, null, policy);

        DomainSnapshot snapshot = inventory.list().getFirst();
        assertThat(snapshot.availability()).isEqualTo(Availability.UNREACHABLE);
        assertThat(snapshot.lastAvailabilityAt()).isEqualTo(availabilityChecked);
        assertThat(snapshot.lastOutcome()).isEqualTo(DomainOutcome.ROBOTS_DENIED);
        assertThat(snapshot.lastSuccessfulFetchAt()).isNull();
        assertThat(snapshot.qualitySampleCount()).isZero();
    }

    @Test
    void includesHistoricalDocumentsWithoutInferringLiveAvailabilityOrQuality() {
        jdbc.update("INSERT INTO web_documents VALUES (?, ?)", HOST, "2026-01-01T00:00:00.000000000Z");
        jdbc.update("INSERT INTO web_documents VALUES (?, ?)", HOST, "2026-03-01T00:00:00.000000000Z");
        jdbc.update("INSERT INTO web_documents VALUES (?, ?)", "example.org", "2026-03-01T00:00:00.000000000Z");

        assertThat(inventory.list()).singleElement().satisfies(snapshot -> {
            assertThat(snapshot.host()).isEqualTo(HOST);
            assertThat(snapshot.firstDiscoveredAt()).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
            assertThat(snapshot.lastStoredDocumentAt()).isEqualTo(Instant.parse("2026-03-01T00:00:00Z"));
            assertThat(snapshot.lastCheckedAt()).isNull();
            assertThat(snapshot.availability()).isEqualTo(Availability.UNKNOWN);
            assertThat(snapshot.suitability()).isEqualTo(Suitability.UNKNOWN);
            assertThat(snapshot.outcomeCounts()).isEqualTo(Map.of());
        });
    }

    @Test
    void rollsDiscoveryAndEvaluationBackWithTheFrontierTransaction() {
        TransactionTemplate frontier = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        frontier.executeWithoutResult(status -> {
            inventory.discover(HOST);
            inventory.record(RUN, HOST, DomainOutcome.LOW_VALUE_HTML, 200, policy);
            status.setRollbackOnly();
        });

        assertThat(inventory.list()).isEmpty();
        assertThat(inventory.isUnsuitable(RUN, HOST)).isFalse();
    }

    private JdbcTemplate openDatabase() {
        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + tempDirectory.resolve("inventory.db"));
        return new JdbcTemplate(dataSource);
    }

    private DomainInventory openInventory(JdbcTemplate database) {
        DomainInventory instance = new DomainInventory(database, new UrlFilter(config),
                new DataSourceTransactionManager(database.getDataSource()));
        instance.initialize();
        return instance;
    }
}
