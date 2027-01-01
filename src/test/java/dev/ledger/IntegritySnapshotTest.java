package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledger.Api.Res;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** /integrity runs its seven queries in one REPEATABLE READ snapshot. */
class IntegritySnapshotTest extends IntegrationTest {

    @Autowired
    PlatformTransactionManager txManager;

    /** Poll /integrity while transfers, holds and reversals commit all the time: it must never report a violation. */
    @Test
    void integrityIsAlwaysOkWhileMoneyIsMovingInParallel() {
        UUID a = api.fundedAccount(1_000_000);
        UUID b = api.fundedAccount(1_000_000);
        AtomicBoolean done = new AtomicBoolean();
        CountDownLatch writersStarted = new CountDownLatch(1);

        CompletableFuture<List<Res>> poller = CompletableFuture.supplyAsync(() -> {
            List<Res> polls = new ArrayList<>();
            try {
                writersStarted.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            while (!done.get()) {
                polls.add(api.get("/integrity"));
            }
            polls.add(api.get("/integrity"));
            return polls;
        });

        try {
            parallel(8, i -> {
                writersStarted.countDown();
                for (int n = 0; n < 25; n++) {
                    UUID from = (i % 2 == 0) ? a : b;
                    UUID to = (i % 2 == 0) ? b : a;
                    Res t = api.transfer(from, to, 1 + n);
                    Res h = api.hold(from, to, 1);
                    if (n % 5 == 0) {
                        api.post("/transfers/" + t.id() + "/reversal", Api.key(), "");
                        api.post("/holds/" + h.id() + "/capture", Api.key(), "");
                    } else {
                        api.post("/holds/" + h.id() + "/release", Api.key(), "");
                    }
                }
                return null;
            });
        } finally {
            done.set(true);
        }

        List<Res> polls = poller.orTimeout(30, TimeUnit.SECONDS).join();
        assertThat(polls.size()).as("the poller must have overlapped with the writers").isGreaterThan(5);
        assertThat(polls).allSatisfy(r -> {
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.json().path("ok").asBoolean()).as(r.raw()).isTrue();
        });
    }

    /**
     * The snapshot itself, observed from outside. Two table locks stall /integrity between its queries, and a write
     * commits while it is stalled. A REPEATABLE READ transaction keeps the snapshot it took for its first query, so
     * the database's record of the oldest data it needs (backend_xmin) must not move. Under READ COMMITTED every
     * query takes a new snapshot, and it would move forward past the write.
     */
    @Test
    void integrityKeepsOneSnapshotAcrossItsQueries() throws Exception {
        Lock transfersLock = lock("transfers"); // the 2nd query reads transfers
        Lock holdsLock = lock("holds"); // the 5th query reads holds
        CompletableFuture<Res> request;
        try {
            request = CompletableFuture.supplyAsync(() -> api.get("/integrity"));
            String atSecondQuery = xminOfBackendWaitingOn("%LEFT JOIN entries e ON e.transfer_id%");

            api.newAccount("CAD"); // commits a write while /integrity is stalled
            transfersLock.release();

            String atFifthQuery = xminOfBackendWaitingOn("%held_minor%");
            assertThat(atFifthQuery).as("the snapshot must not move between queries").isEqualTo(atSecondQuery);
        } finally {
            transfersLock.release();
            holdsLock.release();
        }
        Res r = request.orTimeout(30, TimeUnit.SECONDS).join();
        assertThat(r.json().path("ok").asBoolean()).as(r.raw()).isTrue();
    }

    private String xminOfBackendWaitingOn(String queryPattern) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            String xmin = db.sql("""
                    SELECT backend_xmin::text FROM pg_stat_activity
                    WHERE wait_event_type = 'Lock' AND query LIKE ? AND datname = current_database()
                    LIMIT 1""").param(queryPattern).query(String.class).optional().orElse(null);
            if (xmin != null) {
                return xmin;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("/integrity never waited on a lock matching " + queryPattern);
    }

    /** Holds an ACCESS EXCLUSIVE lock on a table (which even blocks reads) until released. */
    private Lock lock(String table) throws InterruptedException {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> new TransactionTemplate(txManager)
                .executeWithoutResult(status -> {
                    db.sql("LOCK TABLE " + table + " IN ACCESS EXCLUSIVE MODE").update();
                    locked.countDown();
                    try {
                        release.await(60, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        return new Lock(release, holder);
    }

    private static final class Lock {
        private final CountDownLatch released;
        private final CompletableFuture<Void> holder;

        Lock(CountDownLatch released, CompletableFuture<Void> holder) {
            this.released = released;
            this.holder = holder;
        }

        void release() {
            released.countDown();
            holder.join();
        }
    }
}
