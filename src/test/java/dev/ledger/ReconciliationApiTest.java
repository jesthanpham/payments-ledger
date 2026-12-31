package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledger.Api.Res;
import dev.ledger.ReconciliationService.RunView;
import dev.ledger.TestcontainersConfiguration.TestClock;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Each test uses its own past days, because the database is shared by all test classes. Transfers on past days are
 * inserted with SQL (the API always stamps "now"), both entries in one transaction to satisfy the balance trigger.
 */
class ReconciliationApiTest extends IntegrationTest {

    static final String HEADER = "reference,kind,amount_minor,currency\n";
    static final UUID EXTERNAL_CAD = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Autowired
    PlatformTransactionManager txManager;

    @Autowired
    TestClock clock;

    @AfterEach
    void resetClock() {
        clock.reset();
    }

    @Test
    void aFileThatAgreesWithTheLedgerMatchesEverything() {
        UUID account = api.fundedAccount(10_000);
        UUID deposit = insertTransfer("DEPOSIT", account, 500, "2019-01-10T09:00:00Z");
        UUID withdrawal = insertTransfer("WITHDRAWAL", account, 70, "2019-01-10T23:59:59.999999Z");

        Res r = upload("2019-01-10", HEADER + deposit + ",DEPOSIT,500,CAD\r\n" + withdrawal + ",WITHDRAWAL,70,CAD\r\n");

        assertThat(r.status()).isEqualTo(201);
        assertCounts(r, 2, 2, 2);
        assertThat(r.json().path("items")).isEmpty();
        assertThat(r.json().path("date").asString()).isEqualTo("2019-01-10");

        // the stored run reads back the same
        Res again = api.get("/reconciliations/" + r.id());
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.json()).isEqualTo(r.json());
        assertIntegrityOk();
    }

    @Test
    void everyKindOfMismatchIsReportedAndStored() {
        UUID account = api.fundedAccount(10_000);
        UUID ok = insertTransfer("DEPOSIT", account, 100, "2019-01-11T01:00:00Z");
        UUID wrongAmount = insertTransfer("DEPOSIT", account, 200, "2019-01-11T02:00:00Z");
        UUID doubled = insertTransfer("DEPOSIT", account, 300, "2019-01-11T03:00:00Z");
        UUID absent = insertTransfer("DEPOSIT", account, 400, "2019-01-11T04:00:00Z");
        UUID allWrong = insertTransfer("DEPOSIT", account, 600, "2019-01-11T05:00:00Z");
        UUID late = insertTransfer("DEPOSIT", account, 500, "2019-01-11T23:50:00Z");

        Res r = upload("2019-01-11", HEADER
                + ok.toString().toUpperCase() + ",DEPOSIT,100,CAD\n"
                + wrongAmount + ",DEPOSIT,201,CAD\n"
                + doubled + ",DEPOSIT,300,CAD\n"
                + doubled + ",DEPOSIT,300,CAD\n"
                + allWrong + ",WITHDRAWAL,601,USD\n"
                + "mystery-ref,DEPOSIT,5,CAD\n");

        assertThat(r.status()).isEqualTo(201);
        assertCounts(r, 6, 6, 1);
        JsonNode items = api.get("/reconciliations/" + r.id()).json().path("items");
        assertThat(items).extracting(i -> i.path("type").asString()).containsExactly(
                "AMOUNT_MISMATCH", "DUPLICATE_AT_BANK", "MISSING_AT_BANK", "KIND_MISMATCH", "AMOUNT_MISMATCH",
                "CURRENCY_MISMATCH", "MISSING_AT_BANK", "MISSING_IN_LEDGER");
        assertThat(items.get(0).path("reference").asString()).isEqualTo(wrongAmount.toString());
        assertThat(items.get(0).path("ledgerValue").asString()).isEqualTo("200");
        assertThat(items.get(0).path("bankValue").asString()).isEqualTo("201");
        assertThat(items.get(2).path("reference").asString()).isEqualTo(absent.toString());
        assertThat(items.get(2).path("bankValue").isNull()).isTrue();
        assertThat(items.get(2).path("likelyCause").asString()).doesNotContain("tomorrow");
        assertThat(items.get(6).path("reference").asString()).isEqualTo(late.toString());
        assertThat(items.get(6).path("likelyCause").asString()).contains("tomorrow");
        assertThat(items.get(7).path("reference").asString()).isEqualTo("mystery-ref");
        assertThat(items.get(7).path("ledgerValue").isNull()).isTrue();
    }

    @Test
    void aTransferFromAnotherDayIsMissingInLedgerAndSaysWhichDay() {
        UUID account = api.fundedAccount(10_000);
        UUID today = insertTransfer("DEPOSIT", account, 100, "2019-01-13T10:00:00Z");
        UUID dayBefore = insertTransfer("DEPOSIT", account, 200, "2019-01-12T10:00:00Z");
        UUID dayAfter = insertTransfer("DEPOSIT", account, 300, "2019-01-14T10:00:00Z");

        Res r = upload("2019-01-13", HEADER + today + ",DEPOSIT,100,CAD\n"
                + dayBefore.toString().toUpperCase() + ",DEPOSIT,200,CAD\n" + dayAfter + ",DEPOSIT,300,CAD\n");

        assertCounts(r, 1, 3, 1);
        JsonNode items = r.json().path("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0).path("type").asString()).isEqualTo("MISSING_IN_LEDGER");
        assertThat(items.get(0).path("likelyCause").asString()).contains("2019-01-12");
        assertThat(items.get(1).path("likelyCause").asString()).contains("2019-01-14");
    }

    @Test
    void anInternalTransferInTheBankFileIsNotMistakenForAnotherDaysDeposit() {
        UUID account = api.fundedAccount(10_000);
        UUID internal = insertTransfer("TRANSFER", account, 100, "2019-01-18T10:00:00Z");

        Res r = upload("2019-01-18", HEADER + internal + ",DEPOSIT,100,CAD\n");

        assertCounts(r, 0, 1, 0);
        JsonNode item = r.json().path("items").get(0);
        assertThat(item.path("type").asString()).isEqualTo("MISSING_IN_LEDGER");
        assertThat(item.path("likelyCause").asString()).contains("no deposit or withdrawal").doesNotContain("2019-01-18");
    }

    @Test
    void theDayIsAHalfOpenUtcRangeWhateverTheDatabaseSessionTimeZoneIs() {
        UUID account = api.fundedAccount(10_000);
        UUID startOfDay = insertTransfer("DEPOSIT", account, 100, "2019-01-16T00:00:00Z");
        UUID endOfDay = insertTransfer("DEPOSIT", account, 200, "2019-01-16T23:59:59.999999Z");
        insertTransfer("DEPOSIT", account, 300, "2019-01-17T00:00:00Z");
        insertTransfer("DEPOSIT", account, 400, "2019-01-15T23:59:59.999999Z");
        String file = HEADER + startOfDay + ",DEPOSIT,100,CAD\n" + endOfDay + ",DEPOSIT,200,CAD\n";

        // The two rows just outside the day (one microsecond before, exactly at the next midnight) must stay out.
        // Run inside one transaction whose time zone is 13 hours ahead: a range built from local dates would shift.
        RunView run = new TransactionTemplate(txManager).execute(status -> {
            db.sql("SET LOCAL TIME ZONE 'Pacific/Auckland'").update();
            return reconciliation.reconcile(LocalDate.of(2019, 1, 16), file.getBytes(StandardCharsets.UTF_8));
        });

        assertThat(run.ledgerRows()).isEqualTo(2);
        assertThat(run.matched()).isEqualTo(2);
        assertThat(run.items()).isEmpty();
    }

    @Test
    void todayAndTheFutureAreRejectedBecauseTheDayIsNotOver() {
        clock.setNow(Instant.parse("2019-02-10T08:00:00Z"));
        for (String date : new String[] {"2019-02-10", "2019-02-11", "2030-01-01"}) {
            Res r = upload(date, HEADER);
            assertThat(r.status()).as(date).isEqualTo(400);
            assertThat(r.code()).isEqualTo("VALIDATION_FAILED");
        }
        assertThat(upload("2019-02-09", HEADER).status()).isEqualTo(201);
    }

    @Test
    void theDayEndsAtUtcMidnightNotLocalMidnight() {
        clock.setNow(Instant.parse("2019-02-10T00:00:00Z"));
        assertThat(upload("2019-02-09", HEADER).status()).isEqualTo(201);
        clock.setNow(Instant.parse("2019-02-09T23:59:59Z"));
        assertThat(upload("2019-02-09", HEADER).status()).isEqualTo(400);
    }

    @Test
    void aMalformedFileIsRejectedWholeWithItsLineNumberAndStoresNothing() {
        long runsBefore = runCount();
        Res r = upload("2019-01-20", HEADER + "a,DEPOSIT,5,CAD\nb,DEPOSIT,five,CAD\n");
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.code()).isEqualTo("BAD_BANK_FILE");
        assertThat(r.json().path("detail").asString()).contains("line 3");
        assertThat(runCount()).isEqualTo(runsBefore);
    }

    @Test
    void aNulCharacterInTheFileIsABadFileNotAServerError() {
        Res r = upload("2019-01-20", HEADER + "a\u0000b,DEPOSIT,5,CAD\n");
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.code()).isEqualTo("BAD_BANK_FILE");
    }

    @Test
    void badRequestsAreValidationErrors() {
        assertThat(api.postCsv("/reconciliations", HEADER.getBytes(StandardCharsets.UTF_8)).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(upload("yesterday", HEADER).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(upload("2019-13-45", HEADER).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(api.get("/reconciliations/not-a-uuid").code()).isEqualTo("VALIDATION_FAILED");
        // only text/csv is accepted
        Res json = api.post("/reconciliations?date=2019-01-20", null, "{}");
        assertThat(json.status()).isEqualTo(415);
    }

    @Test
    void aFileOverFiveMegabytesIsRejectedWith413() {
        byte[] atLimit = new byte[5 * 1024 * 1024];
        Arrays.fill(atLimit, (byte) 'x');
        Res ok = api.postCsv("/reconciliations?date=2019-01-21", atLimit);
        assertThat(ok.status()).as("exactly 5 MB is read, then rejected as a bad file").isEqualTo(400);
        assertThat(ok.code()).isEqualTo("BAD_BANK_FILE");

        Res r = api.postCsv("/reconciliations?date=2019-01-21", new byte[5 * 1024 * 1024 + 1]);
        assertThat(r.status()).isEqualTo(413);
        assertThat(r.code()).isEqualTo("FILE_TOO_LARGE");
    }

    @Test
    void anUnknownRunIs404() {
        Res r = api.get("/reconciliations/" + UUID.randomUUID());
        assertThat(r.status()).isEqualTo(404);
        assertThat(r.code()).isEqualTo("RECONCILIATION_NOT_FOUND");
    }

    // ---------- helpers ----------

    @Autowired
    ReconciliationService reconciliation;

    private Res upload(String date, String csv) {
        return api.postCsv("/reconciliations?date=" + date, csv.getBytes(StandardCharsets.UTF_8));
    }

    private long runCount() {
        return db.sql("SELECT count(*) FROM reconciliation_runs").query(Long.class).single();
    }

    private static void assertCounts(Res r, int ledgerRows, int bankRows, int matched) {
        assertThat(r.json().path("ledgerRows").asInt()).as(r.raw()).isEqualTo(ledgerRows);
        assertThat(r.json().path("bankRows").asInt()).as(r.raw()).isEqualTo(bankRows);
        assertThat(r.json().path("matched").asInt()).as(r.raw()).isEqualTo(matched);
    }

    /**
     * A CAD DEPOSIT (external to account) or WITHDRAWAL (account to external) stamped with the given time.
     * Balances are updated too, so /integrity stays green for the other tests.
     */
    private UUID insertTransfer(String kind, UUID account, long amount, String createdAt) {
        UUID id = UUID.randomUUID();
        boolean deposit = kind.equals("DEPOSIT");
        UUID from = deposit ? EXTERNAL_CAD : account;
        UUID to = deposit ? account : EXTERNAL_CAD;
        Instant at = Instant.parse(createdAt);
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            db.sql("INSERT INTO transfers (id, kind, from_account_id, to_account_id, amount_minor, currency, created_at) VALUES (?, ?, ?, ?, ?, 'CAD', ?)")
                    .params(id, kind, from, to, amount, Timestamp.from(at)).update();
            insertEntry(id, from, -amount, at);
            insertEntry(id, to, amount, at);
        });
        return id;
    }

    private void insertEntry(UUID transferId, UUID account, long amount, Instant at) {
        long balanceAfter = db.sql("UPDATE accounts SET balance_minor = balance_minor + ? WHERE id = ? RETURNING balance_minor")
                .params(amount, account).query(Long.class).single();
        db.sql("INSERT INTO entries (transfer_id, account_id, amount_minor, balance_after_minor, created_at) VALUES (?, ?, ?, ?, ?)")
                .params(transferId, account, amount, balanceAfter, Timestamp.from(at)).update();
    }
}
