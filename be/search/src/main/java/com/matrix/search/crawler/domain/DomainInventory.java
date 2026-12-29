package com.matrix.search.crawler.domain;

import com.matrix.search.crawler.filter.UrlFilter;
import jakarta.annotation.PostConstruct;
import org.bson.Document;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationUpdate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Date;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.springframework.data.domain.Sort.Direction.ASC;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

/** Stores discovery, fetch results, and content assessments independently of the search index. */
@Component
public class DomainInventory {

    private static final String DOMAINS = "crawler_domains";
    private static final String QUALITY = "crawler_domain_run_quality";
    private static final String DOCUMENTS = "web_documents";
    private static final int DISCOVERY_BATCH_SIZE = 500;

    private final MongoTemplate mongo;
    private final UrlFilter urlFilter;
    private final TransactionTemplate transaction;

    public DomainInventory(MongoTemplate mongo, UrlFilter urlFilter, MongoTransactionManager transactionManager) {
        this.mongo = mongo;
        this.urlFilter = urlFilter;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    @PostConstruct
    void initialize() {
        mongo.indexOps(QUALITY).createIndex(new Index().on("runId", ASC).on("host", ASC).unique());
    }

    public void discover(String host) {
        mongo.upsert(byHost(normalize(host)), onDiscovery(new Date()), DOMAINS);
    }

    public void discoverAll(Iterable<String> hosts) {
        BulkOperations writes = mongo.bulkOps(BulkOperations.BulkMode.ORDERED, DOMAINS);
        int pending = 0;
        Date now = new Date();
        for (String host : hosts) {
            writes.upsert(byHost(normalize(host)), onDiscovery(now));
            if (++pending == DISCOVERY_BATCH_SIZE) {
                writes.execute();
                writes = mongo.bulkOps(BulkOperations.BulkMode.ORDERED, DOMAINS);
                pending = 0;
            }
        }
        if (pending != 0) {
            writes.execute();
        }
    }

    public boolean isUnsuitable(String runId, String host) {
        return mongo.exists(query(qualityKey(runId, normalize(host)).and("unsuitable").is(true)), QUALITY);
    }

    public Set<String> unsuitableHosts(String runId) {
        Query blocked = query(where("runId").is(runId).and("unsuitable").is(true));
        blocked.fields().include("host").exclude("_id");
        return mongo.find(blocked, Document.class, QUALITY).stream()
                .map(row -> row.getString("host")).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Records one settled URL and returns whether its host should stop receiving requests this run.
     * Joins the frontier transaction when called as part of settling a durable URL.
     */
    public boolean record(String runId, String host, DomainOutcome outcome, Integer httpStatus, DomainPolicy policy) {
        return Boolean.TRUE.equals(transaction.execute(status ->
                recordSettlement(runId, host, outcome, httpStatus, policy)
                        || (!assessesQuality(outcome) && isUnsuitable(runId, host))));
    }

    /**
     * Joins a crawler checkpoint and reports a quality block observed during this settlement.
     * Outcomes without a quality sample leave the run's existing eligibility unchanged.
     */
    public boolean recordSettlement(String runId, String host, DomainOutcome outcome, Integer httpStatus,
                                    DomainPolicy policy) {
        String normalizedHost = normalize(host);
        Date now = new Date();
        Availability availability = availabilityOf(outcome);
        boolean success = httpStatus != null && httpStatus >= 200 && httpStatus < 300
                && outcome != DomainOutcome.ROBOTS_DENIED && outcome != DomainOutcome.ROBOTS_HTTP_ERROR;
        Update domain = onDiscovery(now)
                .set("lastCheckedAt", now)
                .set("lastOutcome", outcome.name())
                .set("lastHttpStatus", httpStatus)
                .inc("outcomeCounts." + outcome.name(), 1L);
        if (availability != null) {
            domain.set("availability", availability.name()).set("lastAvailabilityAt", now);
        }
        if (success) {
            domain.set("lastSuccessfulFetchAt", now);
        }
        boolean unsuitable = assessesQuality(outcome)
                && recordQuality(runId, normalizedHost, outcome == DomainOutcome.USEFUL_HTML, policy, now, domain);
        mongo.upsert(byHost(normalizedHost), domain, DOMAINS);
        return unsuitable;
    }

    private static boolean assessesQuality(DomainOutcome outcome) {
        return outcome == DomainOutcome.USEFUL_HTML || outcome == DomainOutcome.LOW_VALUE_HTML;
    }

    private boolean recordQuality(String runId, String host, boolean useful, DomainPolicy policy, Date timestamp,
                                  Update domain) {
        Query key = query(qualityKey(runId, host));
        key.fields().include("sampleCount", "usefulCount", "unsuitable").exclude("_id");
        Document thresholdReached = new Document("$gte", List.of("$sampleCount", policy.minimumQualitySamples()));
        Document ratio = new Document("$divide", List.of("$usefulCount", "$sampleCount"));
        Document belowThreshold = new Document("$lt", List.of(ratio, policy.minimumUsefulRatio()));
        Document unsuitableHost = new Document("$or", List.of(
                new Document("$ifNull", List.of("$unsuitable", false)),
                new Document("$and", List.of(thresholdReached, belowThreshold))));
        AggregationUpdate update = AggregationUpdate.from(List.of(
                context -> new Document("$set", new Document("sampleCount", add("sampleCount", 1L))
                        .append("usefulCount", add("usefulCount", useful ? 1L : 0L))),
                context -> new Document("$set", new Document("unsuitable", unsuitableHost))));
        Document sample = mongo.findAndModify(key, update,
                FindAndModifyOptions.options().upsert(true).returnNew(true), Document.class, QUALITY);
        long samples = number(sample, "sampleCount");
        if (samples < policy.minimumQualitySamples()) {
            return false;
        }
        long usefulSamples = number(sample, "usefulCount");
        boolean unsuitable = sample.getBoolean("unsuitable");
        domain.set("suitability", (unsuitable ? Suitability.UNSUITABLE : Suitability.SUITABLE).name())
                .set("suitabilityCheckedAt", timestamp)
                .set("qualitySampleCount", samples)
                .set("usefulSampleCount", usefulSamples);
        return unsuitable;
    }

    private static Document add(String field, long amount) {
        return new Document("$add", List.of(new Document("$ifNull", List.of("$" + field, 0L)), amount));
    }

    /** Drops working samples after the crawl can no longer be resumed. */
    public void finishRun(String runId) {
        mongo.remove(query(where("runId").is(runId)), QUALITY);
    }

    public List<DomainSnapshot> list() {
        return transaction.execute(status -> {
            Map<String, Document> domains = new TreeMap<>();
            mongo.findAll(Document.class, DOMAINS).forEach(row -> domains.put(row.getString("_id"), row));
            Aggregation history = Aggregation.newAggregation(context -> new Document("$group", new Document(
                    "_id", new Document("$toLower", new Document("$trim",
                            new Document("input", new Document("$ifNull", List.of("$subdomain", ""))))))
                    .append("firstStoredAt", new Document("$min", "$crawledAt"))
                    .append("lastStoredAt", new Document("$max", "$crawledAt"))));
            for (Document stored : mongo.aggregate(history, DOCUMENTS, Document.class)) {
                String host = stored.getString("_id");
                if (!domains.containsKey(host) && !urlFilter.isAllowedHost(host)) {
                    continue;
                }
                Document hostData = domains.computeIfAbsent(host, key -> new Document("_id", key));
                Date discovered = hostData.getDate("firstDiscoveredAt");
                Date firstStored = stored.getDate("firstStoredAt");
                if (firstStored != null && (discovered == null || firstStored.before(discovered))) {
                    hostData.put("firstDiscoveredAt", firstStored);
                }
                hostData.put("lastStoredAt", stored.getDate("lastStoredAt"));
            }
            return domains.values().stream().map(this::snapshot).toList();
        });
    }

    private DomainSnapshot snapshot(Document row) {
        Map<DomainOutcome, Long> counts = new EnumMap<>(DomainOutcome.class);
        Document outcomes = row.get("outcomeCounts", Document.class);
        if (outcomes != null) {
            outcomes.forEach((name, count) -> counts.put(DomainOutcome.valueOf(name), ((Number) count).longValue()));
        }
        String outcome = row.getString("lastOutcome");
        return new DomainSnapshot(row.getString("_id"), instant(row, "firstDiscoveredAt"),
                instant(row, "lastCheckedAt"), outcome == null ? null : DomainOutcome.valueOf(outcome),
                row.getInteger("lastHttpStatus"),
                Availability.valueOf(row.get("availability", Availability.UNKNOWN.name())),
                instant(row, "lastAvailabilityAt"), instant(row, "lastSuccessfulFetchAt"), instant(row, "lastStoredAt"),
                Suitability.valueOf(row.get("suitability", Suitability.UNKNOWN.name())),
                instant(row, "suitabilityCheckedAt"), number(row, "qualitySampleCount"),
                number(row, "usefulSampleCount"), Map.copyOf(counts));
    }

    private static Update onDiscovery(Date now) {
        return new Update().setOnInsert("firstDiscoveredAt", now);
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

    private static Criteria qualityKey(String runId, String host) {
        return where("runId").is(runId).and("host").is(host);
    }

    private static Query byHost(String host) {
        return query(where("_id").is(host));
    }

    private static String normalize(String host) {
        return host.toLowerCase(Locale.ROOT);
    }

    private static Instant instant(Document row, String field) {
        Date date = row.getDate(field);
        return date == null ? null : date.toInstant();
    }

    private static long number(Document row, String field) {
        Number value = row.get(field, Number.class);
        return value == null ? 0L : value.longValue();
    }

    public enum Availability { UNKNOWN, AVAILABLE, HTTP_ERROR, UNREACHABLE, RATE_LIMITED }

    public enum Suitability { UNKNOWN, SUITABLE, UNSUITABLE }

    public record DomainSnapshot(String host, Instant firstDiscoveredAt, Instant lastCheckedAt,
                                 DomainOutcome lastOutcome, Integer lastHttpStatus, Availability availability,
                                 Instant lastAvailabilityAt, Instant lastSuccessfulFetchAt, Instant lastStoredDocumentAt,
                                 Suitability suitability, Instant suitabilityCheckedAt,
                                 long qualitySampleCount, long usefulSampleCount,
                                 Map<DomainOutcome, Long> outcomeCounts) { }
}
