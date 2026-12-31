package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledger.Api.Res;
import java.io.IOException;
import java.net.SocketException;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

class OutageTest extends IntegrationTest {

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    PlatformTransactionManager txManager;

    @Test
    void whileTheDatabaseIsFrozenRequestsGet503AndAfterwardsTheSameKeyWorks() throws Exception {
        UUID alice = api.newAccount("CAD");
        String key = Api.key();
        String body = Api.amountBody(alice, 1_000, "CAD");

        var docker = postgres.getDockerClient();
        docker.pauseContainerCmd(postgres.getContainerId()).exec();
        try {
            Res during = api.post("/deposits", key, body);
            assertThat(during.status()).isEqualTo(503);
            assertThat(during.code()).isEqualTo("TEMPORARILY_UNAVAILABLE");
        } finally {
            docker.unpauseContainerCmd(postgres.getContainerId()).exec();
        }

        Res after = null;
        for (int attempt = 0; attempt < 20; attempt++) { // the pool may need a moment to drop dead connections
            after = api.post("/deposits", key, body);
            if (after.status() != 503) {
                break;
            }
            Thread.sleep(500);
        }
        assertThat(after.status()).isEqualTo(201);
        assertThat(api.balance(alice)).isEqualTo(1_000);
        assertIntegrityOk();
    }

    /** Postgres ends a session that sits idle inside a transaction (SQLSTATE 25P03). The work was rolled back: retry. */
    @Test
    void aSessionEndedForIdlingInATransactionIsAnOutage() {
        AtomicReference<DataAccessException> failure = new AtomicReference<>();
        try {
            new TransactionTemplate(txManager).executeWithoutResult(status -> {
                db.sql("SET LOCAL idle_in_transaction_session_timeout = '100ms'").update();
                try {
                    Thread.sleep(500);
                    db.sql("SELECT 1").query(Integer.class).single();
                } catch (DataAccessException e) {
                    failure.set(e);
                    status.setRollbackOnly();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        } catch (TransactionException e) {
            // the rollback itself fails too, because the connection is gone
        }
        assertThat(failure.get()).hasStackTraceContaining("idle-in-transaction timeout");
        assertThat(ApiErrorHandler.isOutage(failure.get())).isTrue();
        assertThat(new ApiErrorHandler().database(failure.get()).getStatusCode().value()).isEqualTo(503);
    }

    @Test
    void outageClassification() {
        // a lost connection during COMMIT surfaces as a TransactionSystemException wrapping an 08xxx error
        var commitFailure = new TransactionSystemException("commit failed", new SQLException("connection lost", "08006"));
        assertThat(ApiErrorHandler.isOutage(commitFailure)).isTrue();
        assertThat(ApiErrorHandler.isOutage(new TransactionSystemException("commit failed", new IOException("broken pipe")))).isTrue();
        assertThat(ApiErrorHandler.isOutage(new TransactionSystemException("commit failed", new SocketException("reset")))).isTrue();
        assertThat(ApiErrorHandler.isOutage(new TransactionSystemException("commit failed"))).isTrue();
        assertThat(ApiErrorHandler.isOutage(new SQLException("deadlock", "40P01"))).isTrue();
        assertThat(ApiErrorHandler.isOutage(new SQLException("shutting down", "57P01"))).isTrue();

        // a constraint violation at commit is a bug, not an outage
        var constraint = new TransactionSystemException("commit failed", new SQLException("bad transfer", "P0001"));
        assertThat(ApiErrorHandler.isOutage(constraint)).isFalse();
        assertThat(ApiErrorHandler.isOutage(new DataIntegrityViolationException("dup", new SQLException("dup", "23505")))).isFalse();
    }
}
