package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledger.Api.Res;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class LedgerApiTest extends IntegrationTest {

    // ---------- the happy paths, checking balances and entries after every step ----------

    @Test
    void newAccountStartsEmpty() {
        Res r = api.post("/accounts", null, "{\"name\":\"Alice\",\"currency\":\"CAD\"}");
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json().path("type").asString()).isEqualTo("CUSTOMER");
        assertThat(r.json().path("balanceMinor").asLong()).isZero();
        assertThat(r.json().path("availableMinor").asLong()).isZero();
        assertThat(api.get("/accounts/" + r.id() + "/entries").json()).isEmpty();
    }

    @Test
    void depositWithdrawalAndTransferMoveMoneyAndWriteEntries() {
        UUID alice = api.newAccount("CAD");
        UUID bob = api.newAccount("CAD");

        Res deposit = api.deposit(alice, 10_000, "CAD");
        assertThat(deposit.status()).isEqualTo(201);
        assertThat(deposit.json().path("kind").asString()).isEqualTo("DEPOSIT");
        assertThat(api.balance(alice)).isEqualTo(10_000);

        Res transfer = api.transfer(alice, bob, 2_500);
        assertThat(transfer.status()).isEqualTo(201);
        assertThat(transfer.json().path("kind").asString()).isEqualTo("TRANSFER");
        assertThat(api.balance(alice)).isEqualTo(7_500);
        assertThat(api.balance(bob)).isEqualTo(2_500);

        Res withdrawal = api.post("/withdrawals", Api.key(), Api.amountBody(alice, 500, "CAD"));
        assertThat(withdrawal.status()).isEqualTo(201);
        assertThat(withdrawal.json().path("kind").asString()).isEqualTo("WITHDRAWAL");
        assertThat(api.balance(alice)).isEqualTo(7_000);

        // newest first: withdrawal, transfer, deposit
        JsonNode aliceEntries = api.get("/accounts/" + alice + "/entries").json();
        assertThat(aliceEntries).hasSize(3);
        assertEntry(aliceEntries.get(0), -500, 7_000, withdrawal.id());
        assertEntry(aliceEntries.get(1), -2_500, 7_500, transfer.id());
        assertEntry(aliceEntries.get(2), 10_000, 10_000, deposit.id());

        JsonNode bobEntries = api.get("/accounts/" + bob + "/entries").json();
        assertThat(bobEntries).hasSize(1);
        assertEntry(bobEntries.get(0), 2_500, 2_500, transfer.id());

        assertThat(api.get("/transfers/" + transfer.id()).json().path("amountMinor").asLong()).isEqualTo(2_500);
        assertIntegrityOk();
    }

    @Test
    void entriesArePagedNewestFirst() {
        UUID alice = api.newAccount("CAD");
        for (int i = 1; i <= 5; i++) {
            api.deposit(alice, i * 100, "CAD");
        }
        JsonNode firstPage = api.get("/accounts/" + alice + "/entries?limit=2").json();
        assertThat(firstPage).hasSize(2);
        assertThat(firstPage.get(0).path("amountMinor").asLong()).isEqualTo(500);
        assertThat(firstPage.get(1).path("amountMinor").asLong()).isEqualTo(400);

        long beforeId = firstPage.get(1).path("id").asLong();
        JsonNode secondPage = api.get("/accounts/" + alice + "/entries?limit=2&beforeId=" + beforeId).json();
        assertThat(secondPage).hasSize(2);
        assertThat(secondPage.get(0).path("amountMinor").asLong()).isEqualTo(300);
        assertThat(secondPage.get(1).path("amountMinor").asLong()).isEqualTo(200);
    }

    @Test
    void holdReducesAvailableMoneyAndCaptureMovesIt() {
        UUID alice = api.fundedAccount(10_000);
        UUID bob = api.newAccount("CAD");

        Res hold = api.hold(alice, bob, 6_000);
        assertThat(hold.status()).isEqualTo(201);
        assertThat(hold.json().path("status").asString()).isEqualTo("ACTIVE");
        assertThat(api.balance(alice)).isEqualTo(10_000);
        assertThat(api.held(alice)).isEqualTo(6_000);
        assertThat(api.available(alice)).isEqualTo(4_000);
        assertThat(api.get("/accounts/" + alice + "/entries").json()).hasSize(1); // a hold writes no entries

        // held money cannot be spent
        assertThat(api.transfer(alice, bob, 4_001).code()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(api.transfer(alice, bob, 4_000).status()).isEqualTo(201);

        Res capture = api.post("/holds/" + hold.id() + "/capture", Api.key(), "");
        assertThat(capture.status()).isEqualTo(201);
        assertThat(capture.json().path("kind").asString()).isEqualTo("CAPTURE");
        assertThat(capture.json().path("holdId").asString()).isEqualTo(hold.id().toString());
        assertThat(capture.json().path("amountMinor").asLong()).isEqualTo(6_000);
        assertThat(api.balance(alice)).isZero();
        assertThat(api.held(alice)).isZero();
        assertThat(api.balance(bob)).isEqualTo(10_000);

        JsonNode aliceEntries = api.get("/accounts/" + alice + "/entries").json();
        assertEntry(aliceEntries.get(0), -6_000, 0, capture.id());
        assertIntegrityOk();
    }

    @Test
    void releaseMakesTheMoneyAvailableAgain() {
        UUID alice = api.fundedAccount(10_000);
        UUID bob = api.newAccount("CAD");
        Res hold = api.hold(alice, bob, 6_000);

        Res release = api.post("/holds/" + hold.id() + "/release", Api.key(), "");
        assertThat(release.status()).isEqualTo(200);
        assertThat(release.json().path("status").asString()).isEqualTo("RELEASED");
        assertThat(api.held(alice)).isZero();
        assertThat(api.available(alice)).isEqualTo(10_000);
        assertThat(api.balance(bob)).isZero();
        assertIntegrityOk();
    }

    @Test
    void reversalSendsTheMoneyBackExactlyOnce() {
        UUID alice = api.fundedAccount(10_000);
        UUID bob = api.newAccount("CAD");
        Res transfer = api.transfer(alice, bob, 3_000);

        Res reversal = api.post("/transfers/" + transfer.id() + "/reversal", Api.key(), "");
        assertThat(reversal.status()).isEqualTo(201);
        assertThat(reversal.json().path("kind").asString()).isEqualTo("REVERSAL");
        assertThat(reversal.json().path("reversesTransferId").asString()).isEqualTo(transfer.id().toString());
        assertThat(api.balance(alice)).isEqualTo(10_000);
        assertThat(api.balance(bob)).isZero();

        Res again = api.post("/transfers/" + transfer.id() + "/reversal", Api.key(), "");
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.code()).isEqualTo("ALREADY_REVERSED");

        Res reverseTheReversal = api.post("/transfers/" + reversal.id() + "/reversal", Api.key(), "");
        assertThat(reverseTheReversal.status()).isEqualTo(422);
        assertThat(reverseTheReversal.code()).isEqualTo("NOT_REVERSIBLE");
        assertThat(api.balance(alice)).isEqualTo(10_000);
        assertIntegrityOk();
    }

    @Test
    void aDepositCanBeReversedWhileTheMoneyIsStillThere() {
        UUID alice = api.newAccount("CAD");
        Res deposit = api.deposit(alice, 1_000, "CAD");
        assertThat(api.post("/transfers/" + deposit.id() + "/reversal", Api.key(), "").status()).isEqualTo(201);
        assertThat(api.balance(alice)).isZero();
        assertIntegrityOk();
    }

    // ---------- business errors ----------

    @Test
    void insufficientFundsChangesNothing() {
        UUID alice = api.fundedAccount(1_000);
        UUID bob = api.newAccount("CAD");
        Res r = api.transfer(alice, bob, 1_001);
        assertThat(r.status()).isEqualTo(422);
        assertThat(r.code()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(api.balance(alice)).isEqualTo(1_000);
        assertThat(api.balance(bob)).isZero();
        assertThat(api.get("/accounts/" + alice + "/entries").json()).hasSize(1);

        Res withdrawal = api.post("/withdrawals", Api.key(), Api.amountBody(alice, 1_001, "CAD"));
        assertThat(withdrawal.code()).isEqualTo("INSUFFICIENT_FUNDS");
        Res hold = api.hold(alice, bob, 1_001);
        assertThat(hold.code()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(api.held(alice)).isZero();
    }

    @Test
    void reversalFailsWhenTheReceiverAlreadySpentTheMoney() {
        UUID alice = api.fundedAccount(1_000);
        UUID bob = api.newAccount("CAD");
        UUID carol = api.newAccount("CAD");
        Res first = api.transfer(alice, bob, 1_000);
        api.transfer(bob, carol, 1_000);
        Res reversal = api.post("/transfers/" + first.id() + "/reversal", Api.key(), "");
        assertThat(reversal.status()).isEqualTo(422);
        assertThat(reversal.code()).isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    void reversalCannotTakeBackMoneyTheReceiverHasOnHold() {
        UUID alice = api.fundedAccount(1_000);
        UUID bob = api.newAccount("CAD");
        UUID carol = api.newAccount("CAD");
        Res first = api.transfer(alice, bob, 1_000);
        api.hold(bob, carol, 600); // bob still has the money, but only 400 of it is available

        Res reversal = api.post("/transfers/" + first.id() + "/reversal", Api.key(), "");
        assertThat(reversal.status()).isEqualTo(422);
        assertThat(reversal.code()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(api.balance(alice)).isZero();
        assertThat(api.balance(bob)).isEqualTo(1_000);
        assertThat(api.held(bob)).isEqualTo(600);
        assertIntegrityOk();
    }

    @Test
    void aCapturedHoldCanBeRefundedWithAReversal() {
        UUID alice = api.fundedAccount(1_000);
        UUID bob = api.newAccount("CAD");
        Res hold = api.hold(alice, bob, 700);
        Res capture = api.post("/holds/" + hold.id() + "/capture", Api.key(), "");

        Res refund = api.post("/transfers/" + capture.id() + "/reversal", Api.key(), "");
        assertThat(refund.status()).isEqualTo(201);
        assertThat(refund.json().path("kind").asString()).isEqualTo("REVERSAL");
        assertThat(refund.json().path("reversesTransferId").asString()).isEqualTo(capture.id().toString());
        assertThat(api.balance(alice)).isEqualTo(1_000);
        assertThat(api.held(alice)).isZero();
        assertThat(api.balance(bob)).isZero();
        // the hold stays CAPTURED: the refund is a new transfer, history is not rewritten
        assertThat(api.post("/holds/" + hold.id() + "/release", Api.key(), "").code()).isEqualTo("HOLD_NOT_ACTIVE");
        assertIntegrityOk();
    }

    @Test
    void notFoundErrors() {
        UUID missing = UUID.randomUUID();
        UUID alice = api.fundedAccount(100);

        assertThat(api.get("/accounts/" + missing).status()).isEqualTo(404);
        assertThat(api.get("/accounts/" + missing).code()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(api.get("/accounts/" + missing + "/entries").code()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(api.deposit(missing, 100, "CAD").code()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(api.transfer(alice, missing, 1).code()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(api.transfer(missing, alice, 1).code()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(api.hold(alice, missing, 1).code()).isEqualTo("ACCOUNT_NOT_FOUND");

        Res transfer = api.get("/transfers/" + missing);
        assertThat(transfer.status()).isEqualTo(404);
        assertThat(transfer.code()).isEqualTo("TRANSFER_NOT_FOUND");
        assertThat(api.post("/transfers/" + missing + "/reversal", Api.key(), "").code()).isEqualTo("TRANSFER_NOT_FOUND");

        Res hold = api.post("/holds/" + missing + "/capture", Api.key(), "");
        assertThat(hold.status()).isEqualTo(404);
        assertThat(hold.code()).isEqualTo("HOLD_NOT_FOUND");
        assertThat(api.post("/holds/" + missing + "/release", Api.key(), "").code()).isEqualTo("HOLD_NOT_FOUND");
    }

    @Test
    void theExternalAccountsAreNotUsableAsCustomerAccounts() {
        UUID externalCad = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID alice = api.fundedAccount(100);
        assertThat(api.deposit(externalCad, 100, "CAD").code()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(api.transfer(alice, externalCad, 1).code()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(api.get("/accounts/" + externalCad).json().path("type").asString()).isEqualTo("EXTERNAL");
    }

    @Test
    void currencyMismatch() {
        UUID cad = api.fundedAccount(1_000);
        UUID usd = api.newAccount("USD");
        Res deposit = api.deposit(cad, 100, "USD");
        assertThat(deposit.status()).isEqualTo(422);
        assertThat(deposit.code()).isEqualTo("CURRENCY_MISMATCH");
        assertThat(api.post("/withdrawals", Api.key(), Api.amountBody(cad, 100, "USD")).code()).isEqualTo("CURRENCY_MISMATCH");
        assertThat(api.transfer(cad, usd, 100).code()).isEqualTo("CURRENCY_MISMATCH");
        assertThat(api.hold(cad, usd, 100).code()).isEqualTo("CURRENCY_MISMATCH");
        assertThat(api.balance(cad)).isEqualTo(1_000);
    }

    @Test
    void sameAccount() {
        UUID alice = api.fundedAccount(1_000);
        Res r = api.transfer(alice, alice, 100);
        assertThat(r.status()).isEqualTo(422);
        assertThat(r.code()).isEqualTo("SAME_ACCOUNT");
        assertThat(api.hold(alice, alice, 100).code()).isEqualTo("SAME_ACCOUNT");
    }

    @Test
    void aHoldCanOnlyBeUsedOnce() {
        UUID alice = api.fundedAccount(1_000);
        UUID bob = api.newAccount("CAD");

        Res captured = api.hold(alice, bob, 500);
        api.post("/holds/" + captured.id() + "/capture", Api.key(), "");
        Res again = api.post("/holds/" + captured.id() + "/capture", Api.key(), "");
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.code()).isEqualTo("HOLD_NOT_ACTIVE");
        assertThat(api.post("/holds/" + captured.id() + "/release", Api.key(), "").code()).isEqualTo("HOLD_NOT_ACTIVE");

        Res released = api.hold(alice, bob, 100);
        api.post("/holds/" + released.id() + "/release", Api.key(), "");
        assertThat(api.post("/holds/" + released.id() + "/capture", Api.key(), "").code()).isEqualTo("HOLD_NOT_ACTIVE");
        assertThat(api.post("/holds/" + released.id() + "/release", Api.key(), "").code()).isEqualTo("HOLD_NOT_ACTIVE");
        assertThat(api.balance(alice)).isEqualTo(500);
        assertIntegrityOk();
    }

    // ---------- input validation: all 400 VALIDATION_FAILED ----------

    @Test
    void badInputIsRejectedWithValidationFailed() {
        UUID alice = api.fundedAccount(1_000);
        UUID bob = api.newAccount("CAD");
        String a = alice.toString();
        String b = bob.toString();

        String[] badTransferBodies = {
                "not json at all",
                "",
                "{",
                "{}",
                "[]",
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"currency\":\"CAD\"}", // no amount
                "{\"toAccountId\":\"" + b + "\",\"amountMinor\":5,\"currency\":\"CAD\"}", // no from
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"amountMinor\":5}", // no currency
                "{\"fromAccountId\":\"nope\",\"toAccountId\":\"" + b + "\",\"amountMinor\":5,\"currency\":\"CAD\"}",
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"amountMinor\":10.5,\"currency\":\"CAD\"}",
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"amountMinor\":10.0,\"currency\":\"CAD\"}",
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"amountMinor\":1e2,\"currency\":\"CAD\"}",
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"amountMinor\":\"10\",\"currency\":\"CAD\"}",
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"amountMinor\":null,\"currency\":\"CAD\"}",
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"amountMinor\":0,\"currency\":\"CAD\"}",
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"amountMinor\":-5,\"currency\":\"CAD\"}",
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"amountMinor\":100000000001,\"currency\":\"CAD\"}",
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"amountMinor\":99999999999999999999,\"currency\":\"CAD\"}",
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"amountMinor\":5,\"currency\":\"EUR\"}",
                "{\"fromAccountId\":\"" + a + "\",\"toAccountId\":\"" + b + "\",\"amountMinor\":5,\"currency\":\"cad\"}",
        };
        for (String body : badTransferBodies) {
            Res r = api.post("/transfers", Api.key(), body);
            assertThat(r.status()).as(body).isEqualTo(400);
            assertThat(r.code()).as(body).isEqualTo("VALIDATION_FAILED");
        }
        assertThat(api.balance(alice)).isEqualTo(1_000);
        assertThat(api.balance(bob)).isZero();

        // the maximum amount is accepted by validation (and then fails on funds, not on the amount)
        Res atCap = api.transfer(alice, bob, 100_000_000_000L);
        assertThat(atCap.code()).isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    void badInputOnOtherEndpoints() {
        assertThat(api.post("/accounts", null, "{\"name\":\"x\",\"currency\":\"EUR\"}").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(api.post("/accounts", null, "{\"name\":\"\",\"currency\":\"CAD\"}").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(api.post("/accounts", null, "{\"currency\":\"CAD\"}").code()).isEqualTo("VALIDATION_FAILED");
        // Postgres text cannot hold a NUL character; it must be refused here, not become a 500
        Res nul = api.post("/accounts", null, "{\"name\":\"a\\u0000b\",\"currency\":\"CAD\"}");
        assertThat(nul.status()).isEqualTo(400);
        assertThat(nul.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(api.post("/accounts", null, "oops").code()).isEqualTo("VALIDATION_FAILED");

        UUID alice = api.fundedAccount(1_000);
        assertThat(api.post("/deposits", Api.key(), "{\"accountId\":\"" + alice + "\",\"amountMinor\":10.5,\"currency\":\"CAD\"}").code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(api.post("/deposits", Api.key(), "{\"accountId\":\"bad\",\"amountMinor\":5,\"currency\":\"CAD\"}").code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(api.post("/withdrawals", Api.key(), "{\"amountMinor\":5,\"currency\":\"CAD\"}").code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(api.post("/holds", Api.key(), "{}").code()).isEqualTo("VALIDATION_FAILED");

        // bad UUIDs in the path
        assertThat(api.get("/accounts/not-a-uuid").status()).isEqualTo(400);
        assertThat(api.get("/accounts/not-a-uuid").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(api.get("/transfers/123").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(api.post("/transfers/xyz/reversal", Api.key(), "").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(api.post("/holds/xyz/capture", Api.key(), "").code()).isEqualTo("VALIDATION_FAILED");

        // bad paging parameters
        assertThat(api.get("/accounts/" + alice + "/entries?limit=0").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(api.get("/accounts/" + alice + "/entries?limit=201").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(api.get("/accounts/" + alice + "/entries?limit=abc").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(api.get("/accounts/" + alice + "/entries?beforeId=abc").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(api.get("/accounts/" + alice + "/entries?limit=200").status()).isEqualTo(200);
    }

    @Test
    void idempotencyKeyIsRequiredOnMoneyPosts() {
        UUID alice = api.newAccount("CAD");
        String body = Api.amountBody(alice, 100, "CAD");
        String[] badKeys = {null, "", "k".repeat(129)};
        for (String key : badKeys) {
            Res r = api.post("/deposits", key, body);
            assertThat(r.status()).isEqualTo(400);
            assertThat(r.code()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        }
        assertThat(api.post("/deposits", "k".repeat(128), body).status()).isEqualTo(201);
        assertThat(api.post("/deposits", "k", body).status()).isEqualTo(201);

        UUID transfer = api.deposit(alice, 100, "CAD").id();
        assertThat(api.post("/withdrawals", null, body).code()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(api.post("/transfers", null, Api.twoBody(alice, api.newAccount("CAD"), 1, "CAD")).code())
                .isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(api.post("/transfers/" + transfer + "/reversal", null, "").code()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(api.post("/holds", null, Api.twoBody(alice, api.newAccount("CAD"), 1, "CAD")).code())
                .isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(api.post("/holds/" + UUID.randomUUID() + "/capture", null, "").code()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(api.post("/holds/" + UUID.randomUUID() + "/release", null, "").code()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        // creating an account needs no key
        assertThat(api.post("/accounts", null, "{\"name\":\"x\",\"currency\":\"USD\"}").status()).isEqualTo(201);
    }

    // ---------- idempotency ----------

    @Test
    void replayReturnsTheSameStatusAndBodyAndMovesMoneyOnce() {
        UUID alice = api.fundedAccount(10_000);
        UUID bob = api.newAccount("CAD");
        String key = Api.key();

        Res first = api.transfer(key, alice, bob, 1_000);
        Res second = api.transfer(key, alice, bob, 1_000);
        Res third = api.transfer(key, alice, bob, 1_000);

        assertThat(first.status()).isEqualTo(201);
        assertThat(first.replayed()).isFalse();
        for (Res replay : new Res[] {second, third}) {
            assertThat(replay.status()).isEqualTo(201);
            assertThat(replay.replayed()).isTrue();
            assertThat(replay.json()).isEqualTo(first.json());
        }
        assertThat(api.balance(alice)).isEqualTo(9_000);
        assertThat(api.balance(bob)).isEqualTo(1_000);
        assertThat(api.get("/accounts/" + bob + "/entries").json()).hasSize(1);
    }

    @Test
    void replayWorksForEveryMoneyEndpointIncludingTheOnesThatReturn200() {
        UUID alice = api.fundedAccount(10_000);
        UUID bob = api.newAccount("CAD");

        String depositKey = Api.key();
        Res d1 = api.post("/deposits", depositKey, Api.amountBody(alice, 100, "CAD"));
        Res d2 = api.post("/deposits", depositKey, Api.amountBody(alice, 100, "CAD"));
        assertSameResponse(d1, d2);

        String withdrawalKey = Api.key();
        Res w1 = api.post("/withdrawals", withdrawalKey, Api.amountBody(alice, 100, "CAD"));
        Res w2 = api.post("/withdrawals", withdrawalKey, Api.amountBody(alice, 100, "CAD"));
        assertSameResponse(w1, w2);

        String holdKey = Api.key();
        Res h1 = api.post("/holds", holdKey, Api.twoBody(alice, bob, 500, "CAD"));
        Res h2 = api.post("/holds", holdKey, Api.twoBody(alice, bob, 500, "CAD"));
        assertSameResponse(h1, h2);
        assertThat(api.held(alice)).isEqualTo(500);

        String releaseKey = Api.key();
        Res r1 = api.post("/holds/" + h1.id() + "/release", releaseKey, "");
        Res r2 = api.post("/holds/" + h1.id() + "/release", releaseKey, "");
        assertThat(r1.status()).isEqualTo(200);
        assertSameResponse(r1, r2);

        Res hold = api.hold(alice, bob, 700);
        String captureKey = Api.key();
        Res c1 = api.post("/holds/" + hold.id() + "/capture", captureKey, "");
        Res c2 = api.post("/holds/" + hold.id() + "/capture", captureKey, "");
        assertSameResponse(c1, c2);

        String reversalKey = Api.key();
        Res v1 = api.post("/transfers/" + w1.id() + "/reversal", reversalKey, "");
        Res v2 = api.post("/transfers/" + w1.id() + "/reversal", reversalKey, "");
        assertSameResponse(v1, v2);

        // 10000 +100 deposit -100 withdrawal -700 capture +100 reversed withdrawal
        assertThat(api.balance(alice)).isEqualTo(9_400);
        assertThat(api.balance(bob)).isEqualTo(700);
        assertThat(api.held(alice)).isZero();
        assertIntegrityOk();
    }

    @Test
    void reusingAKeyWithADifferentRequestIsRejected() {
        UUID alice = api.fundedAccount(10_000);
        UUID bob = api.newAccount("CAD");
        String key = Api.key();
        assertThat(api.transfer(key, alice, bob, 1_000).status()).isEqualTo(201);

        Res differentAmount = api.transfer(key, alice, bob, 1_001);
        assertThat(differentAmount.status()).isEqualTo(422);
        assertThat(differentAmount.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        Res differentTarget = api.transfer(key, alice, api.newAccount("CAD"), 1_000);
        assertThat(differentTarget.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        Res differentEndpoint = api.post("/deposits", key, Api.amountBody(alice, 1_000, "CAD"));
        assertThat(differentEndpoint.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");

        assertThat(api.balance(alice)).isEqualTo(9_000);
        assertThat(api.balance(bob)).isEqualTo(1_000);
    }

    @Test
    void whitespaceAndFieldOrderInTheJsonDoNotChangeTheRequestHash() {
        UUID alice = api.fundedAccount(10_000);
        UUID bob = api.newAccount("CAD");
        String key = Api.key();
        Res first = api.post("/transfers", key, Api.twoBody(alice, bob, 100, "CAD"));
        String reordered = "{ \"currency\" : \"CAD\",\n \"amountMinor\": 100, \"toAccountId\":\"" + bob
                + "\", \"fromAccountId\":\"" + alice + "\" }";
        Res second = api.post("/transfers", key, reordered);
        assertThat(second.status()).isEqualTo(201);
        assertThat(second.replayed()).isTrue();
        assertThat(second.json()).isEqualTo(first.json());
    }

    @Test
    void aFailedRequestDoesNotBurnItsKey() {
        UUID alice = api.newAccount("CAD");
        UUID bob = api.newAccount("CAD");
        String key = Api.key();

        Res failed = api.transfer(key, alice, bob, 500);
        assertThat(failed.code()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(db.sql("SELECT count(*) FROM idempotency_keys WHERE key = ?").param(key).query(Long.class).single()).isZero();

        // the failure is not remembered: once there is money the same key works
        api.deposit(alice, 1_000, "CAD");
        Res retried = api.transfer(key, alice, bob, 500);
        assertThat(retried.status()).isEqualTo(201);
        assertThat(retried.replayed()).isFalse();
        assertThat(api.balance(bob)).isEqualTo(500);

        // and a key that failed validation or hit a business error can later be used for a different request
        String key2 = Api.key();
        assertThat(api.post("/transfers", key2, "garbage").status()).isEqualTo(400);
        assertThat(api.transfer(key2, alice, UUID.randomUUID(), 1).code()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(api.transfer(key2, alice, bob, 100).status()).isEqualTo(201);
    }

    // ---------- misc ----------

    @Test
    void onlyHealthIsExposedByActuator() {
        assertThat(api.get("/actuator/health").status()).isEqualTo(200);
        assertThat(api.get("/actuator/env").status()).isEqualTo(404);
        assertThat(api.get("/actuator/beans").status()).isEqualTo(404);
    }

    @Test
    void unknownRouteGivesAProblemDocument() {
        Res r = api.get("/nothing-here");
        assertThat(r.status()).isEqualTo(404);
        assertThat(r.code()).isEqualTo("NOT_FOUND");
    }

    private void assertEntry(JsonNode entry, long amount, long balanceAfter, UUID transferId) {
        assertThat(entry.path("amountMinor").asLong()).isEqualTo(amount);
        assertThat(entry.path("balanceAfterMinor").asLong()).isEqualTo(balanceAfter);
        assertThat(entry.path("transferId").asString()).isEqualTo(transferId.toString());
    }

    private void assertSameResponse(Res original, Res replay) {
        assertThat(original.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.status()).isEqualTo(original.status());
        assertThat(replay.json()).isEqualTo(original.json());
    }
}
