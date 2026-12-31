package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import dev.ledger.Api.Res;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * One account row is stuck (its lock is held from outside the app). Requests for it must give up quickly and hand
 * their connection back, so requests for other accounts still get one. Runs with the real 2.5 second wait for a free
 * connection, not the longer one the other tests use, which would hide the problem.
 */
@TestPropertySource(properties = "spring.datasource.hikari.connection-timeout=2500")
class LockTimeoutTest extends IntegrationTest {

    private static final int HOT_REQUESTS = 30; // more than the 20 pooled connections

    private record Timed(Res res, double seconds) {
    }

    @Autowired
    PostgreSQLContainer postgres;

    @Autowired
    DataSource dataSource;

    @Test
    void aStuckAccountFailsFastAndDoesNotStarveOtherAccounts() throws Exception {
        assertThat(dataSource.unwrap(HikariDataSource.class).getConnectionTimeout()).isEqualTo(2500);
        UUID stuck = api.fundedAccount(100_000);
        UUID target = api.newAccount("CAD");
        UUID alice = api.fundedAccount(1_000);
        UUID bob = api.newAccount("CAD");
        String[] keys = new String[HOT_REQUESTS];
        for (int i = 0; i < HOT_REQUESTS; i++) {
            keys[i] = Api.key();
        }

        List<Timed> results;
        try (Connection outside = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            outside.setAutoCommit(false);
            try (var lock = outside.prepareStatement("SELECT 1 FROM accounts WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, stuck);
                lock.executeQuery();
            }
            results = parallel(HOT_REQUESTS + 5, i -> {
                if (i >= HOT_REQUESTS) {
                    sleep(500); // by now the stuck requests hold every connection
                }
                long start = System.nanoTime();
                Res r = i < HOT_REQUESTS ? api.transfer(keys[i], stuck, target, 1) : api.transfer(alice, bob, 1);
                return new Timed(r, (System.nanoTime() - start) / 1e9);
            });
            outside.rollback();
        }

        assertThat(results.subList(HOT_REQUESTS, HOT_REQUESTS + 5)).as("other accounts")
                .allSatisfy(t -> assertThat(t.res().status()).as(t.res().raw()).isEqualTo(201));
        assertThat(results.subList(0, HOT_REQUESTS)).as("the stuck account").allSatisfy(t -> {
            assertThat(t.res().status()).as(t.res().raw()).isEqualTo(503);
            assertThat(t.res().code()).isEqualTo("TEMPORARILY_UNAVAILABLE");
            assertThat(t.seconds()).isLessThan(5);
        });

        // The failed requests left nothing behind, so a retry with the same key works and pays once.
        assertThat(api.transfer(keys[0], stuck, target, 1).status()).isEqualTo(201);
        assertThat(api.balance(stuck)).isEqualTo(99_999);
        assertIntegrityOk();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
