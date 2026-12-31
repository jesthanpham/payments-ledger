package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledger.Api.Res;
import dev.ledger.TestcontainersConfiguration.TestClock;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** POST /reconciliations reads the ledger in one REPEATABLE READ snapshot, and what that snapshot can and cannot see. */
class ReconciliationSnapshotTest extends IntegrationTest {

    private static final String HEADER = "reference,kind,amount_minor,currency\n";
    private static final UUID EXTERNAL_CAD = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Autowired
    PlatformTransactionManager txManager;

    @Autowired
    TestClock clock;

    @AfterEach
    void resetClock() {
        clock.reset();
    }

    /**
     * A table lock stalls the request on its first query while it waits in pg_stat_activity. A deposit for the day
     * commits during that stall, before the lock is released. The request took its snapshot before the wait, so it
     * must not see the deposit: the result is the ledger as it was, in both of its queries. Under READ COMMITTED each
     * query takes a new snapshot after the wait, sees the deposit, and the result would show it as matched.
     */
    @Test
    void aDepositCommittedWhileTheRequestIsStalledIsNotInItsSnapshot() throws Exception {
        UUID account = api.fundedAccount(10_000);
        UUID before = insertTransfer("DEPOSIT", account, 100, "2019-03-05T09:00:00Z");
        UUID during = UUID.randomUUID();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch commitNow = new CountDownLatch(1);

        // Holds ACCESS EXCLUSIVE on transfers (which blocks even reads), then commits the new deposit and lets go.
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> new TransactionTemplate(txManager)
                .executeWithoutResult(status -> {
                    db.sql("LOCK TABLE transfers IN ACCESS EXCLUSIVE MODE").update();
                    locked.countDown();
                    await(commitNow);
                    insertTransferRows(during, "DEPOSIT", account, 200, Instant.parse("2019-03-05T10:00:00Z"));
                }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<Res> request;
        try {
            String file = HEADER + before + ",DEPOSIT,100,CAD\n" + during + ",DEPOSIT,200,CAD\n";
            request = CompletableFuture.supplyAsync(() -> upload("2019-03-05", file));
            waitUntilBackendWaitsOnTransfers();
        } finally {
            commitNow.countDown();
        }
        writer.orTimeout(30, TimeUnit.SECONDS).join();
        Res r = request.orTimeout(30, TimeUnit.SECONDS).join();

        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        assertThat(r.json().path("ledgerRows").asInt()).as(r.raw()).isEqualTo(1);
        assertThat(r.json().path("bankRows").asInt()).as(r.raw()).isEqualTo(2);
        assertThat(r.json().path("matched").asInt()).as(r.raw()).isEqualTo(1);
        JsonNode items = r.json().path("items");
        assertThat(items).as(r.raw()).hasSize(1);
        assertThat(items.get(0).path("type").asString()).isEqualTo("MISSING_IN_LEDGER");
        assertThat(items.get(0).path("reference").asString()).isEqualTo(during.toString());
        // The deposit is committed now, so a request that starts later does see it.
        Res later = upload("2019-03-05", HEADER + before + ",DEPOSIT,100,CAD\n" + during + ",DEPOSIT,200,CAD\n");
        assertThat(later.json().path("matched").asInt()).as(later.raw()).isEqualTo(2);
    }

    /**
     * DOCUMENTED LIMIT, not a fix. transfers.created_at defaults to now(), which is the time the transaction
     * STARTED. A deposit whose transaction starts on day D but commits after a reconciliation of D has run is
     * missing from that run, and the run says so (MISSING_IN_LEDGER, "no deposit or withdrawal"). Reconciling D
     * again after the commit matches it. A bank file listing the deposit therefore needs a re-run for such a row.
     */
    @Test
    void aDepositStartedOnDayDButCommittedAfterTheRunIsMissingFromThatRun() throws Exception {
        // The day is taken from the database's own clock inside the slow transaction, because that is the clock the
        // created_at default uses. Reading the JVM clock first would break if the run crossed 00:00 UTC in between.
        AtomicReference<LocalDate> dayRef = new AtomicReference<>();
        UUID account = api.fundedAccount(10_000);
        UUID deposit = UUID.randomUUID();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch commitNow = new CountDownLatch(1);

        // created_at is left to the column default, so it is the time this transaction starts.
        CompletableFuture<Void> slow = CompletableFuture.runAsync(() -> new TransactionTemplate(txManager)
                .executeWithoutResult(status -> {
                    // now() is the transaction's start time, so this is the day the deposit will be stamped with
                    dayRef.set(LocalDate.parse(
                            db.sql("SELECT (now() AT TIME ZONE 'UTC')::date::text").query(String.class).single()));
                    started.countDown();
                    await(commitNow);
                    db.sql("INSERT INTO transfers (id, kind, from_account_id, to_account_id, amount_minor, currency) VALUES (?, 'DEPOSIT', ?, ?, 300, 'CAD')")
                            .params(deposit, EXTERNAL_CAD, account).update();
                    insertEntry(deposit, EXTERNAL_CAD, -300);
                    insertEntry(deposit, account, 300);
                }));
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        LocalDate day = dayRef.get();

        Res first;
        Res second;
        try {
            // just after midnight, so day D is over
            clock.setNow(day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).plusSeconds(1));
            String file = HEADER + deposit + ",DEPOSIT,300,CAD\n";
            first = upload(day.toString(), file);
        } finally {
            commitNow.countDown();
        }
        slow.orTimeout(30, TimeUnit.SECONDS).join();
        second = upload(day.toString(), HEADER + deposit + ",DEPOSIT,300,CAD\n");

        assertThat(first.status()).as(first.raw()).isEqualTo(201);
        JsonNode firstItem = itemFor(first, deposit);
        assertThat(firstItem.path("type").asString()).as(first.raw()).isEqualTo("MISSING_IN_LEDGER");
        assertThat(firstItem.path("likelyCause").asString()).contains("no deposit or withdrawal");

        assertThat(second.status()).as(second.raw()).isEqualTo(201);
        assertThat(itemFor(second, deposit)).as("the second run matches the deposit").isNull();
        assertThat(second.json().path("matched").asInt()).as(second.raw()).isGreaterThanOrEqualTo(1);
    }

    /** The item for one reference, or null. Other tests leave today's rows in the ledger, so the counts are not exact. */
    private static JsonNode itemFor(Res r, UUID reference) {
        for (JsonNode item : r.json().path("items")) {
            if (item.path("reference").asString().equals(reference.toString())) {
                return item;
            }
        }
        return null;
    }

    private Res upload(String date, String csv) {
        return api.postCsv("/reconciliations?date=" + date, csv.getBytes(StandardCharsets.UTF_8));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Waits (on the database's own view, not on time) until the request is blocked on the lock reading transfers. */
    private void waitUntilBackendWaitsOnTransfers() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            Long waiting = db.sql("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE wait_event_type = 'Lock' AND query LIKE '%FROM transfers%created_at >=%'
                      AND datname = current_database()""").query(Long.class).single();
            if (waiting > 0) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("the reconciliation never waited on the lock on transfers");
    }

    /** A committed CAD deposit stamped with the given time. */
    private UUID insertTransfer(String kind, UUID account, long amount, String createdAt) {
        UUID id = UUID.randomUUID();
        new TransactionTemplate(txManager).executeWithoutResult(
                status -> insertTransferRows(id, kind, account, amount, Instant.parse(createdAt)));
        return id;
    }

    /** Inside the caller's transaction: both entries and the balance update, so the balance trigger is satisfied. */
    private void insertTransferRows(UUID id, String kind, UUID account, long amount, Instant at) {
        db.sql("INSERT INTO transfers (id, kind, from_account_id, to_account_id, amount_minor, currency, created_at) VALUES (?, ?, ?, ?, ?, 'CAD', ?)")
                .params(id, kind, EXTERNAL_CAD, account, amount, Timestamp.from(at)).update();
        insertEntry(id, EXTERNAL_CAD, -amount);
        insertEntry(id, account, amount);
    }

    private void insertEntry(UUID transferId, UUID account, long amount) {
        long balanceAfter = db.sql("UPDATE accounts SET balance_minor = balance_minor + ? WHERE id = ? RETURNING balance_minor")
                .params(amount, account).query(Long.class).single();
        db.sql("INSERT INTO entries (transfer_id, account_id, amount_minor, balance_after_minor) VALUES (?, ?, ?, ?)")
                .params(transferId, account, amount, balanceAfter).update();
    }
}
