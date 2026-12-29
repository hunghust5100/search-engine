package com.matrix.search.storage;

import com.matrix.search.config.MongoConfig;
import com.matrix.search.support.MongoIntegrationTest;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.mongodb.test.autoconfigure.DataMongoTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Update;

import java.nio.file.Path;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

@DataMongoTest
@Import(MongoConfig.class)
class MongoBackendLeaseTest extends MongoIntegrationTest {

    @TempDir
    Path temp;

    @Autowired
    MongoTemplate mongo;

    @Autowired
    MongoTransactionManager manager;

    @Test
    void rejectsAnActiveSecondOwnerAndFencesTheExpiredOwnerAfterTakeover() throws Exception {
        try (var firstIndex = new BackendOwnerLock(temp.resolve("first").toString());
             var secondIndex = new BackendOwnerLock(temp.resolve("second").toString());
             var first = new MongoBackendLease(mongo, manager);
             var second = new MongoBackendLease(mongo, manager)) {
            first.acquire();
            first.runFenced(() -> mongo.insert(new Document("_id", "active-run"), "lease_test_writes"));

            assertThatThrownBy(second::acquire).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Another search backend");
            first.assertHeld();

            // Simulate expiration during a stopped/paused backend process in this isolated database.
            mongo.updateFirst(query(where("_id").is("backend")),
                    new Update().set("expiresAt", new Date(0)), MongoBackendLease.COLLECTION);
            second.acquire();
            assertThatThrownBy(() -> first.runFenced(() -> mongo.insert(new Document("_id", "stale"),
                    "lease_test_writes"))).isInstanceOf(IllegalStateException.class).hasMessageContaining("lost");
            first.close();

            second.runFenced(() -> mongo.insert(new Document("_id", "recovered"), "lease_test_writes"));
            assertThat(mongo.findAll(Document.class, "lease_test_writes")).extracting(row -> row.getString("_id"))
                    .containsExactlyInAnyOrder("active-run", "recovered");
        }
    }
}
