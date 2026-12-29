package com.matrix.search.storage;

import com.mongodb.MongoException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.context.annotation.DependsOn;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.AggregationUpdate;
import org.springframework.data.mongodb.core.query.BasicQuery;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

/** One backend owns the crawler data and its Lucene index for a MongoDB database. */
@Component
@DependsOn("backendOwnerLock")
@Slf4j
public final class MongoBackendLease implements AutoCloseable {

    static final String COLLECTION = "backend_leases";
    private static final String ID = "backend";
    private static final Duration LIFETIME = Duration.ofMinutes(2);
    private static final long HEARTBEAT_SECONDS = 20;
    private final MongoTemplate mongo;
    private final TransactionTemplate transactions;
    private final Object writeLock = new Object();
    private final String owner = UUID.randomUUID().toString();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("mongo-backend-lease").daemon(true).factory());
    private volatile boolean lost;

    public MongoBackendLease(MongoTemplate mongo, MongoTransactionManager manager) {
        this.mongo = mongo;
        this.transactions = new TransactionTemplate(manager);
    }

    @PostConstruct
    void acquire() {
        try {
            mongo.upsert(query(where("_id").is(ID)),
                    new Update().setOnInsert("expiresAt", new Date(0)), COLLECTION);
        } catch (DuplicateKeyException ignored) {
            // Another backend created the single lease row concurrently.
        }
        Query available = new BasicQuery(new Document("_id", ID)
                .append("$expr", new Document("$lte", List.of("$expiresAt", "$$NOW"))));
        if (mongo.updateFirst(available, expires(new Document("owner", owner)), COLLECTION).getMatchedCount() != 1) {
            throw new IllegalStateException("Another search backend owns this MongoDB database");
        }
        heartbeat.scheduleWithFixedDelay(this::renew, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Fence a Mongo mutation by writing the lease row in the same transaction.
     * A successor cannot acquire the row and commit until this transaction releases it.
     */
    public void fence() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("MongoDB backend fencing requires a transaction");
        }
        requireLocalLease();
        if (mongo.updateFirst(ownedAndUnexpired(), new Update().inc("writeFence", 1L), COLLECTION)
                .getMatchedCount() != 1) {
            throw leaseLost();
        }
    }

    public void assertHeld() {
        requireLocalLease();
        if (!mongo.exists(ownedAndUnexpired(), COLLECTION)) {
            throw leaseLost();
        }
    }

    public void runFenced(Runnable operation) {
        callFenced(() -> {
            operation.run();
            return null;
        });
    }

    public <T> T callFenced(Supplier<T> operation) {
        for (int retry = 0; ; retry++) {
            try {
                synchronized (writeLock) {
                    return transactions.execute(status -> {
                        fence();
                        return operation.get();
                    });
                }
            } catch (RuntimeException ex) {
                if (retry >= 6 || !isRetryable(ex)) {
                    throw ex;
                }
                try {
                    Thread.sleep(10L << retry);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    ex.addSuppressed(interrupted);
                    throw ex;
                }
            }
        }
    }

    private static boolean isRetryable(RuntimeException failure) {
        boolean retryable = failure instanceof DuplicateKeyException;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof MongoException mongoFailure) {
                if (mongoFailure.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL)) {
                    return false;
                }
                retryable |= mongoFailure.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL);
            }
        }
        return retryable;
    }

    private void renew() {
        if (lost) {
            return;
        }
        try {
            synchronized (writeLock) {
                if (mongo.updateFirst(ownedAndUnexpired(), expires(new Document()), COLLECTION).getMatchedCount() != 1) {
                    leaseLost();
                    log.error("MongoDB backend lease expired or changed owners");
                }
            }
        } catch (RuntimeException ex) {
            log.warn("Could not renew the MongoDB backend lease", ex);
        }
    }

    private Query ownedAndUnexpired() {
        return new BasicQuery(new Document("_id", ID).append("owner", owner)
                .append("$expr", new Document("$gt", List.of("$expiresAt", "$$NOW"))));
    }

    private static AggregationUpdate expires(Document fields) {
        fields.append("expiresAt", new Document("$add", List.of("$$NOW", LIFETIME.toMillis())));
        return AggregationUpdate.from(List.of(context -> new Document("$set", fields)));
    }

    private void requireLocalLease() {
        if (lost) {
            throw leaseLost();
        }
    }

    private IllegalStateException leaseLost() {
        lost = true;
        return new IllegalStateException("Search backend lost ownership of this MongoDB database");
    }

    @Override
    @PreDestroy
    public void close() {
        lost = true;
        heartbeat.shutdownNow();
        try {
            synchronized (writeLock) {
                mongo.updateFirst(query(where("_id").is(ID).and("owner").is(owner)),
                        new Update().set("expiresAt", new Date(0)).unset("owner"), COLLECTION);
            }
        } catch (RuntimeException ex) {
            log.warn("Could not release the MongoDB backend lease; it will expire", ex);
        }
    }
}
