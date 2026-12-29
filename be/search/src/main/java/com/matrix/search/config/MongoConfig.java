package com.matrix.search.config;

import com.mongodb.MongoException;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;

@Configuration(proxyBeanMethods = false)
public class MongoConfig {

    @Bean
    MongoTransactionManager transactionManager(MongoDatabaseFactory databaseFactory) {
        return new MongoTransactionManager(databaseFactory,
                TransactionOptions.builder().writeConcern(WriteConcern.MAJORITY).build()) {
            @Override
            protected void doCommit(MongoTransactionObject transaction) throws Exception {
                for (int retry = 0; ; retry++) {
                    try {
                        transaction.commitTransaction();
                        return;
                    } catch (MongoException ex) {
                        if (retry >= 3 || !ex.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL)) {
                            throw ex;
                        }
                        try {
                            Thread.sleep(25L << retry);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            ex.addSuppressed(interrupted);
                            throw ex;
                        }
                    }
                }
            }
        };
    }
}
