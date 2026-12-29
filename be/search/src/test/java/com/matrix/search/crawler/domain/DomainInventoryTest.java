package com.matrix.search.crawler.domain;

import com.matrix.search.crawler.domain.DomainInventory.Availability;
import com.matrix.search.crawler.domain.DomainInventory.DomainSnapshot;
import com.matrix.search.crawler.domain.DomainInventory.Suitability;
import com.matrix.search.crawler.dto.CrawlStartRequest;
import com.matrix.search.crawler.filter.UrlFilter;
import com.matrix.search.config.CrawlerConfig;
import com.matrix.search.support.MongoIntegrationTest;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Date;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class DomainInventoryTest extends MongoIntegrationTest {

    private static final String HOST = "school.hust.edu.vn";
    private static final String RUN = "run-1";

    private DomainPolicy policy;
    @Autowired
    private CrawlerConfig config;
    @Autowired
    private MongoTemplate mongo;
    @Autowired
    private MongoTransactionManager manager;
    @Autowired
    private UrlFilter filter;
    @Autowired
    private DomainInventory inventory;

    @BeforeEach
    void setUp() {
        policy = DomainPolicy.resolve(config, CrawlStartRequest.builder().build());
        mongo.remove(new Query(), "crawler_domains");
        mongo.remove(new Query(), "crawler_domain_run_quality");
        mongo.remove(new Query(), "web_documents");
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

        DomainInventory restarted = new DomainInventory(mongo, filter, manager);
        assertThat(restarted.record(RUN, HOST, DomainOutcome.LOW_VALUE_HTML, 200, policy)).isTrue();
        assertThat(restarted.isUnsuitable(RUN, HOST)).isTrue();
        assertThat(restarted.unsuitableHosts(RUN)).containsExactly(HOST);
        assertThat(restarted.unsuitableHosts("run-2")).isEmpty();
        DomainSnapshot poor = restarted.list().getFirst();
        assertThat(poor.firstDiscoveredAt()).isEqualTo(discovered);
        assertThat(poor.lastSuccessfulFetchAt()).isEqualTo(poor.lastCheckedAt());
        assertThat(poor.availability()).isEqualTo(Availability.AVAILABLE);
        assertThat(poor.suitability()).isEqualTo(Suitability.UNSUITABLE);
        assertThat(poor.qualitySampleCount()).isEqualTo(5);
        assertThat(poor.usefulSampleCount()).isZero();
        assertThat(poor.outcomeCounts()).containsEntry(DomainOutcome.LOW_VALUE_HTML, 5L)
                .containsEntry(DomainOutcome.ROBOTS_DENIED, 1L);

        assertThat(restarted.record(RUN, HOST, DomainOutcome.USEFUL_HTML, 200, policy)).isTrue();
        assertThat(restarted.record(RUN, HOST, DomainOutcome.USEFUL_HTML, 200, policy)).isTrue();
        assertThat(restarted.record(RUN, HOST, DomainOutcome.NETWORK_ERROR, null, policy)).isTrue();
        restarted.finishRun(RUN);
        assertThat(restarted.unsuitableHosts(RUN)).isEmpty();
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
        storeHistoricalDocument(1L, "  SCHOOL.HUST.EDU.VN  ", "2026-01-01T00:00:00Z");
        storeHistoricalDocument(2L, HOST, "2026-03-01T00:00:00Z");
        storeHistoricalDocument(3L, "example.org", "2026-03-01T00:00:00Z");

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
        TransactionTemplate frontier = new TransactionTemplate(manager);
        frontier.executeWithoutResult(status -> {
            inventory.discover(HOST);
            inventory.record(RUN, HOST, DomainOutcome.LOW_VALUE_HTML, 200, policy);
            status.setRollbackOnly();
        });

        assertThat(inventory.list()).isEmpty();
        assertThat(inventory.isUnsuitable(RUN, HOST)).isFalse();
        assertThat(inventory.unsuitableHosts(RUN)).isEmpty();
    }

    private void storeHistoricalDocument(long id, String host, String crawledAt) {
        mongo.insert(new Document("_id", id).append("url", "https://" + host.trim() + "/" + id)
                .append("subdomain", host).append("crawledAt", Date.from(Instant.parse(crawledAt))), "web_documents");
    }
}
