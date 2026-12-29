package com.matrix.search.crawler.service;

import com.matrix.search.crawler.domain.DomainInventory;
import com.matrix.search.crawler.domain.DomainOutcome;
import com.matrix.search.crawler.domain.DomainPolicy;
import com.matrix.search.crawler.dto.CrawlStatusResponse;
import com.matrix.search.crawler.dto.RawCrawledPage;
import com.matrix.search.crawler.model.CrawlState;
import com.matrix.search.crawler.service.HostFrontier.Task;
import com.matrix.search.storage.MongoBackendLease;
import com.mongodb.MongoException;
import jakarta.annotation.PostConstruct;
import org.bson.Document;
import org.springframework.context.annotation.DependsOn;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.BasicQuery;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.springframework.data.domain.Sort.Direction.ASC;
import static org.springframework.data.domain.Sort.Direction.DESC;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

@Repository
@DependsOn("mongoBackendLease")
public class CrawlSessionStore {

    private static final String RUNS = "crawl_runs";
    private static final String URLS = "crawl_urls";
    private static final String COOLDOWNS = "crawl_host_cooldowns";
    private static final String DEADLINES = "crawl_host_deadlines";
    private static final String QUEUED = "QUEUED";
    private static final String FETCHING = "FETCHING";
    private static final String DONE = "DONE";
    private static final String EXPORT_PENDING = "PENDING";
    private static final String EXPORT_COMPLETE = "COMPLETE";
    private static final int TASK_BATCH_SIZE = 500;
    private static final int TASK_BATCH_BYTES = 512 * 1024;
    private static final int MAX_REFILL = 1_024;

    record Settings(List<String> seeds, int maxPages, int maxDepth, int threads, String domainSuffix,
                    boolean respectRobotsTxt, long delayMs, int timeoutMs, String userAgent,
                    DomainPolicy policy) { }

    record Session(String id, Settings settings, CrawlStatusResponse status) { }

    record Result(DomainOutcome outcome, Integer httpStatus, List<Task> discovered,
                  Set<String> discoveredHosts, long retryAt, RawCrawledPage page) { }

    record Settled(List<Task> queued, boolean unsuitable) { }

    private final MongoTemplate mongo;
    private final DomainInventory inventory;
    private final MongoBackendLease lease;

    public CrawlSessionStore(MongoTemplate mongo, DomainInventory inventory, MongoBackendLease lease) {
        this.mongo = mongo;
        this.inventory = inventory;
        this.lease = lease;
    }

    @PostConstruct
    void initialize() {
        lease.assertHeld();
        mongo.indexOps(RUNS).createIndex(new Index().on("runNumber", DESC).unique());
        mongo.indexOps(RUNS).createIndex(new Index().on("exportState", ASC).on("runNumber", ASC));
        mongo.indexOps(URLS).createIndex(new Index().on("runId", ASC).on("url", ASC).unique());
        mongo.indexOps(URLS).createIndex(new Index()
                .on("runId", ASC).on("state", ASC).on("retried", DESC).on("sequence", ASC));
        mongo.indexOps(COOLDOWNS).createIndex(new Index().on("runId", ASC).on("host", ASC).unique());
        mongo.indexOps(COOLDOWNS).createIndex(new Index().on("host", ASC).on("readyAt", DESC));
        mongo.indexOps(DEADLINES).createIndex(new Index().on("readyAt", ASC).expire(Duration.ZERO));

        Query unfinished = query(where("state").in(CrawlState.RUNNING.name(), CrawlState.STOPPING.name()));
        unfinished.fields().include("_id");
        mongo.find(unfinished, Document.class, RUNS)
                .forEach(run -> finish(run.getString("_id"), CrawlState.STOPPED));
    }

    String create(Settings settings, Set<String> discoveredHosts) {
        String id = UUID.randomUUID().toString();
        return checkpointConfirmed(() -> {
            if (pendingExportRunId().isPresent()) {
                throw new IllegalStateException("The previous crawl is finishing its index and snapshots.");
            }
            Document previous = latestRun();
            if (previous != null && isActive(previous.getString("state"))) {
                throw new IllegalStateException("Another crawl is still active.");
            }
            long runNumber = previous == null ? 1 : number(previous, "runNumber") + 1;
            if (previous != null && !CrawlState.COMPLETED.name().equals(previous.getString("state"))) {
                inventory.finishRun(previous.getString("_id"));
            }

            List<Task> seeds = uniqueTasks(settings.seeds().stream().map(url -> new Task(url, 0, 0)).toList());
            insertTasks(id, seeds, 0);
            long queued = seeds.size();
            inventory.discoverAll(discoveredHosts);
            mongo.insert(new Document("_id", id)
                    .append("runNumber", runNumber)
                    .append("state", CrawlState.RUNNING.name())
                    .append("startedAt", new Date())
                    .append("seeds", settings.seeds())
                    .append("maxPages", settings.maxPages())
                    .append("maxDepth", settings.maxDepth())
                    .append("threads", settings.threads())
                    .append("domainSuffix", settings.domainSuffix())
                    .append("respectRobots", settings.respectRobotsTxt())
                    .append("delayMs", settings.delayMs())
                    .append("timeoutMs", settings.timeoutMs())
                    .append("userAgent", settings.userAgent())
                    .append("allowedHosts", List.copyOf(settings.policy().allowedHosts()))
                    .append("blockedHosts", List.copyOf(settings.policy().blockedHosts()))
                    .append("minimumQualitySamples", settings.policy().minimumQualitySamples())
                    .append("minimumUsefulRatio", settings.policy().minimumUsefulRatio())
                    .append("attempts", 0L)
                    .append("crawled", 0L)
                    .append("failed", 0L)
                    .append("backedOff", 0L)
                    .append("stored", 0L)
                    .append("contentSkipped", 0L)
                    .append("persistenceFailed", 0L)
                    .append("discovered", queued)
                    .append("robotsSkipped", 0L)
                    .append("unsuitableSkipped", 0L)
                    .append("queued", queued)
                    .append("nextSequence", queued), RUNS);
            return id;
        }, () -> mongo.exists(byId(id), RUNS) ? Optional.of(id) : Optional.empty());
    }

    Session latest() {
        Document run = latestRun();
        return run == null ? null : mapSession(run);
    }

    private Document latestRun() {
        return mongo.findOne(new Query().with(Sort.by(DESC, "runNumber")), Document.class, RUNS);
    }

    void resume(String id) {
        Query stopped = query(where("_id").is(id).and("state").in(CrawlState.STOPPED.name(), CrawlState.FAILED.name()));
        String launchId = UUID.randomUUID().toString();
        checkpointConfirmed(() -> {
            if (pendingExportRunId().isPresent()) {
                throw new IllegalStateException("The previous crawl is finishing its index and snapshots.");
            }
            if (mongo.updateFirst(stopped, new Update().set("state", CrawlState.RUNNING.name())
                    .set("launchId", launchId).unset("finishedAt"), RUNS).getModifiedCount() != 1) {
                throw new IllegalStateException("No crawl session is available to resume.");
            }
            return true;
        }, () -> mongo.exists(query(where("_id").is(id).and("launchId").is(launchId)), RUNS)
                ? Optional.of(true) : Optional.empty());
    }

    void stopping(String id) {
        lease.runFenced(() -> mongo.updateFirst(query(where("_id").is(id).and("state").is(CrawlState.RUNNING.name())),
                new Update().set("state", CrawlState.STOPPING.name()), RUNS));
    }

    CrawlState finish(String id, CrawlState requested) {
        if (isActive(requested.name()) || requested == CrawlState.IDLE) {
            throw new IllegalArgumentException("Crawl finish requires a terminal state");
        }
        return checkpointConfirmed(() -> {
            Document run = mongo.findOne(byId(id), Document.class, RUNS);
            if (run == null) {
                throw new IllegalStateException("Unknown crawl session: " + id);
            }
            CrawlState previous = CrawlState.valueOf(run.getString("state"));
            if (!isActive(previous.name())) {
                return previous;
            }
            long replay = mongo.updateMulti(query(where("runId").is(id).and("state").is(FETCHING)),
                    new Update().set("state", QUEUED).unset("reservationId"), URLS).getModifiedCount();
            // A request may have left the process after its committed claim. Keep its charge.
            boolean budgetExhausted = number(run, "attempts") >= number(run, "maxPages");
            boolean drained = number(run, "queued") + replay == 0;
            CrawlState state = requested == CrawlState.STOPPED && (budgetExhausted || drained)
                    ? CrawlState.COMPLETED : requested;
            Update completion = new Update().set("state", state.name()).set("finishedAt", new Date())
                    .inc("interruptedFetches", replay).inc("queued", replay);
            // Preserve a real worker failure in status and still index/export an exhausted run.
            if (state == CrawlState.COMPLETED || budgetExhausted) {
                completion.set("exportState", EXPORT_PENDING);
                inventory.finishRun(id);
            }
            mongo.updateFirst(byId(id), completion, RUNS);
            return state;
        }, () -> Optional.ofNullable(mongo.findOne(byId(id), Document.class, RUNS))
                .map(run -> CrawlState.valueOf(run.getString("state"))).filter(state -> !isActive(state.name())));
    }

    public Optional<String> pendingExportRunId() {
        Query pending = query(where("exportState").is(EXPORT_PENDING)).with(Sort.by(ASC, "runNumber"));
        pending.fields().include("_id");
        return Optional.ofNullable(mongo.findOne(pending, Document.class, RUNS)).map(run -> run.getString("_id"));
    }

    public void markExportComplete(String id) {
        lease.runFenced(() -> mongo.updateFirst(query(where("_id").is(id).and("exportState").is(EXPORT_PENDING)),
                new Update().set("exportState", EXPORT_COMPLETE).set("exportedAt", new Date()), RUNS));
    }

    void requireDatabaseOwner() {
        lease.assertHeld();
    }

    List<Task> refill(String id, Set<String> residentUrls, Set<String> excludeHosts, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        Criteria queued = where("runId").is(id).and("state").is(QUEUED);
        if (!excludeHosts.isEmpty()) {
            queued.and("host").nin(excludeHosts);
        }
        int batch = Math.min(limit, MAX_REFILL);
        Query selected = query(queued).cursorBatchSize(batch)
                .with(Sort.by(Sort.Order.desc("retried"), Sort.Order.asc("sequence")));
        projectTask(selected);
        if (residentUrls.isEmpty()) {
            selected.limit(batch);
            return mongo.find(selected, Document.class, URLS).stream().map(CrawlSessionStore::mapTask).toList();
        }
        // Filter the bounded resident set on the client to keep legacy long URLs out of a BSON $nin.
        try (var rows = mongo.stream(selected, Document.class, URLS)) {
            return rows.filter(row -> !residentUrls.contains(row.getString("url"))).limit(batch)
                    .map(CrawlSessionStore::mapTask).toList();
        }
    }

    Task currentTask(String id, Task task) {
        Query queued = query(taskKey(id, task).and("state").is(QUEUED));
        projectTask(queued);
        return Optional.ofNullable(mongo.findOne(queued, Document.class, URLS))
                .map(CrawlSessionStore::mapTask).orElse(null);
    }

    private static void projectTask(Query query) {
        query.fields().include("url", "host", "depth", "redirects", "retried").exclude("_id");
    }

    private static Task mapTask(Document row) {
        return new Task(row.getString("url"), row.getString("host"), row.getInteger("depth"),
                row.getInteger("redirects"), row.get("retried", false));
    }

    HostPacing.Checkpoint readHostState(String id, String host) {
        var row = mongo.findOne(query(where("runId").is(id).and("host").is(host)), Document.class, COOLDOWNS);
        var pacing = row == null ? HostPacing.NORMAL : new HostPacing(row.get("penaltyLevel", 0),
                row.get("successStreak", 0));
        return new HostPacing.Checkpoint(Math.max(readyAt(row), hostReadyAt(host)), pacing);
    }

    long hostReadyAt(String host) {
        var latest = mongo.findOne(byId(host), Document.class, DEADLINES);
        // Preserve any live deadline recorded before the cross-run collection was introduced.
        Query legacy = query(where("host").is(host).and("readyAt").gt(new Date())).with(Sort.by(DESC, "readyAt"));
        legacy.fields().include("readyAt").exclude("_id");
        return Math.max(readyAt(latest), readyAt(mongo.findOne(legacy, Document.class, COOLDOWNS)));
    }

    private static long readyAt(Document row) {
        return row == null || row.getDate("readyAt") == null ? 0L : row.getDate("readyAt").getTime();
    }

    // The reservation and cooldown must be durable before a request leaves the process.
    long reserveFetch(String id, Task task, long readyAt) {
        String reservationId = UUID.randomUUID().toString();
        AtomicReference<Long> reserved = new AtomicReference<>();
        return checkpointConfirmed(() -> {
            Query available = new BasicQuery(new Document("_id", id).append("state", CrawlState.RUNNING.name())
                    .append("$expr", new Document("$lt", List.of("$attempts", "$maxPages"))));
            available.fields().include("attempts").include("maxPages");
            Document run = mongo.findAndModify(available, new Update().inc("attempts", 1L).inc("queued", -1L),
                    FindAndModifyOptions.options().returnNew(true), Document.class, RUNS);
            if (run == null) {
                return -1L;
            }
            Query queued = query(taskKey(id, task).and("state").is(QUEUED));
            if (mongo.updateFirst(queued, new Update().set("state", FETCHING)
                    .set("reservationId", reservationId), URLS).getModifiedCount() != 1) {
                throw new IllegalStateException("Crawl task is no longer queued: " + task.url());
            }
            if (readyAt > 0L) {
                saveCooldown(id, task.host(), readyAt, null);
            }
            long remaining = number(run, "maxPages") - number(run, "attempts");
            reserved.set(remaining);
            return remaining;
        }, () -> mongo.exists(query(taskKey(id, task).and("reservationId").is(reservationId)
                .and("state").is(FETCHING)), URLS) ? Optional.ofNullable(reserved.get()) : Optional.empty());
    }

    // A task, its counters, retry, newly discovered URLs, and quality evidence settle together.
    Settled settle(String id, Task task, Result result, DomainPolicy policy,
                   Supplier<DomainOutcome> publish, HostPacing.Checkpoint pacing) {
        return settle(id, task, result, policy, publish, pacing, Integer.MAX_VALUE);
    }

    Settled settle(String id, Task task, Result result, DomainPolicy policy,
                   Supplier<DomainOutcome> publish, HostPacing.Checkpoint pacing, int maxDepth) {
        List<Task> candidates = uniqueTasks(result.discovered());
        List<String> otherHosts = result.discoveredHosts().stream()
                .filter(host -> !host.equals(task.host())).toList();
        String settlementId = UUID.randomUUID().toString();
        AtomicReference<Settled> persisted = new AtomicReference<>();
        return checkpointConfirmed(() -> {
            DomainOutcome outcome = result.page() == null ? result.outcome() : publish.get();
            boolean retry = outcome == DomainOutcome.RATE_LIMITED && !task.retriedAfterBackoff();
            boolean crawled = outcome == DomainOutcome.USEFUL_HTML || outcome == DomainOutcome.LOW_VALUE_HTML
                    || outcome == DomainOutcome.HTML_UNASSESSED;
            Update complete = new Update().set("state", retry ? QUEUED : DONE)
                    .set("settlementId", settlementId).set("expandable", crawled || outcome == DomainOutcome.REDIRECT)
                    .unset("reservationId");
            if (retry) {
                complete.set("retried", true);
            }
            Query active = query(taskKey(id, task).and("state").in(QUEUED, FETCHING));
            active.fields().include("state", "depth");
            Document before = mongo.findAndModify(active, complete, Document.class, URLS);
            if (before == null) {
                throw new IllegalStateException("Crawl task is no longer active: " + task.url());
            }
            if (pacing != null) {
                saveCooldown(id, task.host(), pacing.readyAt(), pacing.pacing());
            } else if (outcome == DomainOutcome.RATE_LIMITED) {
                saveCooldown(id, task.host(), result.retryAt(), null);
            }
            boolean unsuitable = false;
            if (outcome == null) {
                inventory.discoverAll(result.discoveredHosts());
            } else {
                // The outcome write already creates the current host if it has not been discovered.
                inventory.discoverAll(otherHosts);
                unsuitable = inventory.recordSettlement(id, task.host(), outcome, result.httpStatus(), policy);
            }

            int bestDepth = before.getInteger("depth");
            List<Task> eligible = atBestDepth(candidates, task.depth(), bestDepth, maxDepth);
            Rediscovery discovered = rediscover(id, eligible, maxDepth);
            boolean robotsSkipped = switch (outcome) {
                case ROBOTS_DENIED, ROBOTS_NETWORK_ERROR, ROBOTS_RATE_LIMITED, ROBOTS_HTTP_ERROR,
                     ROBOTS_REDIRECT_REJECTED -> true;
                case null, default -> false;
            };
            boolean failed = !crawled && !robotsSkipped && outcome != null && outcome != DomainOutcome.REDIRECT;
            long countNew = discovered.newTasks().size();
            long queueChange = countNew + discovered.reopened().size() + count(retry)
                    - count(QUEUED.equals(before.getString("state")));
            Update counters = new Update()
                    .inc("crawled", count(crawled)).inc("failed", count(failed))
                    .inc("backedOff", count(outcome == DomainOutcome.RATE_LIMITED))
                    .inc("stored", count(outcome == DomainOutcome.USEFUL_HTML))
                    .inc("contentSkipped", count(outcome == DomainOutcome.LOW_VALUE_HTML))
                    .inc("discovered", countNew).inc("queued", queueChange)
                    .inc("robotsSkipped", count(robotsSkipped)).inc("unsuitableSkipped", count(outcome == null));
            Query run = byId(id);
            if (countNew == 0) {
                mongo.updateFirst(run, counters, RUNS);
            } else {
                run.fields().include("nextSequence");
                Document previous = mongo.findAndModify(run, counters.inc("nextSequence", countNew),
                        Document.class, RUNS);
                insertTasks(id, discovered.newTasks(), number(previous, "nextSequence"));
            }
            List<Task> queued = new ArrayList<>();
            if (retry) {
                queued.add(new Task(task.url(), task.host(), bestDepth, task.redirects(), true));
            }
            queued.addAll(discovered.newTasks());
            queued.addAll(discovered.reopened());
            Settled settled = new Settled(List.copyOf(queued), unsuitable);
            persisted.set(settled);
            return settled;
        }, () -> mongo.exists(query(taskKey(id, task).and("settlementId").is(settlementId)), URLS)
                ? Optional.ofNullable(persisted.get()) : Optional.empty());
    }

    void recordPersistenceFailure(String id) {
        lease.runFenced(() -> mongo.updateFirst(byId(id), new Update().inc("persistenceFailed", 1L), RUNS));
    }

    private record Rediscovery(List<Task> newTasks, List<Task> reopened) { }

    private Rediscovery rediscover(String id, List<Task> tasks, int maxDepth) {
        List<Task> unseen = new ArrayList<>();
        List<Task> reopened = new ArrayList<>();
        for (List<Task> batch : batches(tasks)) {
            Query existing = query(where("runId").is(id).and("url").in(batch.stream().map(Task::url).toList()))
                    .limit(batch.size()).cursorBatchSize(batch.size());
            existing.fields().include("url", "state", "depth", "expandable", "retried");
            Map<String, Document> known = new HashMap<>();
            mongo.find(existing, Document.class, URLS).forEach(row -> known.put(row.getString("url"), row));
            BulkOperations updates = mongo.bulkOps(BulkOperations.BulkMode.ORDERED, URLS);
            int shortened = 0;
            for (Task task : batch) {
                Document previous = known.get(task.url());
                if (previous == null) {
                    unseen.add(task);
                    continue;
                }
                if (task.depth() >= previous.getInteger("depth")) {
                    continue;
                }
                Update update = new Update().set("depth", task.depth()).set("redirects", task.redirects());
                if (DONE.equals(previous.getString("state")) && previous.get("expandable", true)
                        && task.depth() < maxDepth) {
                    // A completed page can now reach previously out-of-scope children.
                    update.set("state", QUEUED);
                    reopened.add(new Task(task.url(), task.host(), task.depth(), task.redirects(),
                            previous.get("retried", false)));
                }
                updates.updateOne(query(where("_id").is(previous.get("_id"))), update);
                shortened++;
            }
            if (shortened != 0) {
                updates.execute();
            }
        }
        return new Rediscovery(unseen, reopened);
    }

    private void insertTasks(String id, List<Task> tasks, long sequence) {
        for (List<Task> batch : batches(tasks)) {
            List<Document> rows = new ArrayList<>(batch.size());
            for (Task task : batch) {
                rows.add(new Document("runId", id)
                        .append("url", task.url())
                        .append("host", task.host())
                        .append("depth", task.depth())
                        .append("redirects", task.redirects())
                        .append("retried", task.retriedAfterBackoff())
                        .append("state", QUEUED)
                        .append("sequence", sequence++));
            }
            mongo.insert(rows, URLS);
        }
    }

    private static List<List<Task>> batches(List<Task> tasks) {
        List<List<Task>> batches = new ArrayList<>();
        int start = 0;
        long bytes = 0;
        for (int i = 0; i < tasks.size(); i++) {
            Task task = tasks.get(i);
            // Three bytes per UTF-16 unit bounds UTF-8, plus headroom for field names and BSON metadata.
            long size = 3L * (task.url().length() + task.host().length()) + 256;
            if (i > start && (i - start >= TASK_BATCH_SIZE || bytes + size > TASK_BATCH_BYTES)) {
                batches.add(tasks.subList(start, i));
                start = i;
                bytes = 0;
            }
            bytes += size;
        }
        if (start < tasks.size()) {
            batches.add(tasks.subList(start, tasks.size()));
        }
        return batches;
    }

    private static List<Task> atBestDepth(List<Task> candidates, int fetchedDepth, int bestDepth, int maxDepth) {
        return candidates.stream()
                .map(task -> new Task(task.url(), task.host(), bestDepth + task.depth() - fetchedDepth,
                        task.redirects(), task.retriedAfterBackoff()))
                .filter(task -> task.depth() <= maxDepth)
                .toList();
    }

    private static List<Task> uniqueTasks(List<Task> tasks) {
        var byUrl = new LinkedHashMap<String, Task>();
        for (Task task : tasks) {
            byUrl.merge(task.url(), task, (first, second) -> second.depth() < first.depth() ? second : first);
        }
        return List.copyOf(byUrl.values());
    }

    void saveHostCooldown(String id, String host, long readyAt, HostPacing pacing) {
        lease.runFenced(() -> saveCooldown(id, host, readyAt, pacing));
    }

    void recordRobotsDeferral(String id, String host, DomainOutcome outcome, Integer httpStatus, DomainPolicy policy) {
        lease.runFenced(() -> inventory.recordSettlement(id, host, outcome, httpStatus, policy));
    }

    private void saveCooldown(String id, String host, long readyAt, HostPacing pacing) {
        mongo.upsert(byId(host), new Update().max("readyAt", new Date(readyAt)), DEADLINES);
        if (pacing != null) {
            mongo.upsert(query(where("runId").is(id).and("host").is(host)), new Update()
                    .max("readyAt", new Date(readyAt))
                    .set("penaltyLevel", pacing.penaltyLevel()).set("successStreak", pacing.successStreak()), COOLDOWNS);
        }
    }

    private <T> T checkpointConfirmed(Supplier<T> work, Supplier<Optional<T>> reconcile) {
        try {
            return lease.callFenced(work);
        } catch (RuntimeException failure) {
            if (!isUnknownCommit(failure)) {
                throw failure;
            }
            try {
                Optional<T> committed = reconcile.get();
                if (committed.isPresent()) {
                    return committed.get();
                }
            } catch (RuntimeException readFailure) {
                failure.addSuppressed(readFailure);
            }
            throw failure;
        }
    }

    private static boolean isUnknownCommit(RuntimeException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof MongoException mongoFailure
                    && mongoFailure.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL)) {
                return true;
            }
        }
        return false;
    }

    private Session mapSession(Document run) {
        String id = run.getString("_id");
        DomainPolicy policy = new DomainPolicy(Set.copyOf(run.getList("allowedHosts", String.class)),
                Set.copyOf(run.getList("blockedHosts", String.class)), run.getInteger("minimumQualitySamples"),
                run.getDouble("minimumUsefulRatio"));
        Settings settings = new Settings(run.getList("seeds", String.class), run.getInteger("maxPages"),
                run.getInteger("maxDepth"), run.getInteger("threads"), run.getString("domainSuffix"),
                run.getBoolean("respectRobots"), number(run, "delayMs"), run.getInteger("timeoutMs"),
                run.getString("userAgent"), policy);
        CrawlState state = CrawlState.valueOf(run.getString("state"));
        Date finishedAt = run.getDate("finishedAt");
        Instant finished = finishedAt == null ? null : finishedAt.toInstant();
        long attempts = number(run, "attempts");
        long queued = number(run, "queued");
        CrawlStatusResponse snapshot = CrawlStatusResponse.builder()
                .runId(id)
                .state(state)
                .exportPending(EXPORT_PENDING.equals(run.getString("exportState")))
                .resumable((state == CrawlState.STOPPED || state == CrawlState.FAILED)
                        && queued > 0 && attempts < settings.maxPages())
                .startedAt(run.getDate("startedAt").toInstant())
                .finishedAt(finished)
                .seedUrls(settings.seeds())
                .allowedHosts(policy.allowedHosts().stream().sorted().toList())
                .blockedHosts(policy.blockedHosts().stream().sorted().toList())
                .maxPages(settings.maxPages())
                .maxDepth(settings.maxDepth())
                .threads(settings.threads())
                .pageFetchAttempts(attempts)
                .pagesCrawled(number(run, "crawled"))
                .pagesFailed(number(run, "failed"))
                .pageRequestsBackedOff(number(run, "backedOff"))
                .pagesStored(number(run, "stored"))
                .pagesSkippedContent(number(run, "contentSkipped"))
                .pagesFailedPersistence(number(run, "persistenceFailed"))
                .interruptedFetchAttempts(Optional.ofNullable(run.get("interruptedFetches", Number.class))
                        .map(Number::longValue).orElse(0L))
                .urlsDiscovered(number(run, "discovered"))
                .urlsSkippedRobots(number(run, "robotsSkipped"))
                .urlsSkippedUnsuitable(number(run, "unsuitableSkipped"))
                .urlsQueued(queued)
                .build();
        return new Session(id, settings, snapshot);
    }

    private static Query byId(String id) {
        return query(where("_id").is(id));
    }

    private static boolean isActive(String state) {
        return CrawlState.RUNNING.name().equals(state) || CrawlState.STOPPING.name().equals(state);
    }

    private static Criteria taskKey(String id, Task task) {
        return where("runId").is(id).and("url").is(task.url());
    }

    private static long number(Document document, String field) {
        return document.get(field, Number.class).longValue();
    }

    private static long count(boolean included) {
        return included ? 1L : 0L;
    }
}
