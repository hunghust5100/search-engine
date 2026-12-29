package com.matrix.search.support;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionConfigurationException;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

@ExtendWith(MongoIntegrationTest.ReplicaSetCondition.class)
@ContextConfiguration(initializers = MongoIntegrationTest.IsolatedDatabase.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class MongoIntegrationTest {

    private static final String CONFIGURED_URI = System.getenv("TEST_MONGODB_URI");
    private static final String URI = CONFIGURED_URI == null
            ? "mongodb://localhost:27017/?replicaSet=rs0&directConnection=true"
            : CONFIGURED_URI;

    private static MongoClient client() {
        return MongoClients.create(MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(URI))
                .applyToClusterSettings(settings -> settings.serverSelectionTimeout(2, TimeUnit.SECONDS))
                .build());
    }

    static final class ReplicaSetCondition implements ExecutionCondition {
        private static final ConditionEvaluationResult AVAILABILITY = checkReplicaSet();

        @Override
        public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
            return AVAILABILITY;
        }

        private static ConditionEvaluationResult checkReplicaSet() {
            try (MongoClient mongo = client()) {
                Document hello = mongo.getDatabase("admin").runCommand(new Document("hello", 1));
                if (hello.getString("setName") == null || !hello.getBoolean("isWritablePrimary", false)) {
                    throw new IllegalStateException("MongoDB did not report a writable replica set primary");
                }
                return ConditionEvaluationResult.enabled("MongoDB replica set is available");
            } catch (MongoException | IllegalArgumentException | IllegalStateException ex) {
                if (CONFIGURED_URI != null) {
                    throw new ExtensionConfigurationException("TEST_MONGODB_URI requires a writable replica set", ex);
                }
                return ConditionEvaluationResult.disabled("Start the MongoDB replica set to run these tests");
            }
        }
    }

    public static final class IsolatedDatabase implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            String database = "hust_search_test_" + UUID.randomUUID().toString().replace("-", "");
            TestPropertyValues.of(
                    "spring.mongodb.uri=" + URI,
                    "spring.mongodb.database=" + database
            ).applyTo(context);

            DefaultListableBeanFactory beans = (DefaultListableBeanFactory) context.getBeanFactory();
            beans.registerDisposableBean(database, () -> {
                try (MongoClient mongo = client()) {
                    mongo.getDatabase(database).drop();
                }
            });
        }
    }
}
