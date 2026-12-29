package com.matrix.search.config;

import com.mongodb.ClientSessionOptions;
import com.mongodb.MongoException;
import com.mongodb.client.ClientSession;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MongoConfigTest {

    private final ClientSession session = mock(ClientSession.class);
    private final MongoDatabaseFactory database = mock(MongoDatabaseFactory.class);

    @Test
    void retriesAnUncertainCommitOnTheSameSessionWithoutReplayingTheTransactionBody() {
        MongoException ambiguous = new MongoException("commit reply lost");
        ambiguous.addLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL);
        doThrow(ambiguous).doNothing().when(session).commitTransaction();
        TransactionTemplate transaction = transaction();
        AtomicInteger writes = new AtomicInteger();

        transaction.executeWithoutResult(status -> writes.incrementAndGet());

        assertThat(writes.get()).isOne();
        verify(session, times(2)).commitTransaction();
    }

    @Test
    void leavesDefiniteCommitErrorsForTheCaller() {
        MongoException rejected = new MongoException("definite commit failure");
        doThrow(rejected).when(session).commitTransaction();
        TransactionTemplate transaction = transaction();

        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {}))
                .isInstanceOf(TransactionSystemException.class).hasCause(rejected);
        verify(session).commitTransaction();
    }

    private TransactionTemplate transaction() {
        when(database.getSession(any(ClientSessionOptions.class))).thenReturn(session);
        return new TransactionTemplate(new MongoConfig().transactionManager(database));
    }
}
