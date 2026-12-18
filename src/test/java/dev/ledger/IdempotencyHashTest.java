package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledger.Api.Res;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * The request hash decides whether a repeated key is "the same request". Every field and every operation name must
 * be part of it, or a different request would be answered with the saved reply of another one.
 */
class IdempotencyHashTest extends IntegrationTest {

    @Test
    void theCurrencyIsPartOfTheHashOfEveryMoneyRequestThatHasOne() {
        UUID alice = api.fundedAccount(100_000);
        UUID bob = api.newAccount("CAD");
        String twoAccounts = Api.twoBody(alice, bob, 100, "CAD");
        String twoAccountsUsd = Api.twoBody(alice, bob, 100, "USD");

        for (String path : new String[] {"/transfers", "/holds"}) {
            String key = Api.key();
            assertThat(api.post(path, key, twoAccounts).status()).as(path).isEqualTo(201);
            Res other = api.post(path, key, twoAccountsUsd);
            assertThat(other.status()).as(path).isEqualTo(422);
            assertThat(other.code()).as(path).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        }
        for (String path : new String[] {"/deposits", "/withdrawals"}) {
            String key = Api.key();
            assertThat(api.post(path, key, Api.amountBody(alice, 100, "CAD")).status()).as(path).isEqualTo(201);
            Res other = api.post(path, key, Api.amountBody(alice, 100, "USD"));
            assertThat(other.status()).as(path).isEqualTo(422);
            assertThat(other.code()).as(path).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        }
    }

    @Test
    void sameKeyAndBodyOnTransfersThenHoldsIsAReuseInBothOrders() {
        UUID alice = api.fundedAccount(100_000);
        UUID bob = api.newAccount("CAD");
        String body = Api.twoBody(alice, bob, 100, "CAD");

        String key = Api.key();
        assertThat(api.post("/transfers", key, body).status()).isEqualTo(201);
        Res hold = api.post("/holds", key, body);
        assertThat(hold.status()).isEqualTo(422);
        assertThat(hold.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");

        String otherKey = Api.key();
        assertThat(api.post("/holds", otherKey, body).status()).isEqualTo(201);
        Res transfer = api.post("/transfers", otherKey, body);
        assertThat(transfer.status()).isEqualTo(422);
        assertThat(transfer.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void sameKeyAndBodyOnDepositsThenWithdrawalsIsAReuse() {
        UUID alice = api.fundedAccount(100_000);
        String body = Api.amountBody(alice, 100, "CAD");
        String key = Api.key();
        assertThat(api.post("/deposits", key, body).status()).isEqualTo(201);
        assertThat(api.post("/withdrawals", key, body).code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");

        String otherKey = Api.key();
        assertThat(api.post("/withdrawals", otherKey, body).status()).isEqualTo(201);
        assertThat(api.post("/deposits", otherKey, body).code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    /**
     * Capture, release and reversal take only an id from the path, so only the operation name tells them apart.
     * The id is used for all three: the first call succeeds, and the second is refused on the hash before any
     * lookup of that id happens.
     */
    @Test
    void sameKeyAndIdOnCaptureReleaseAndReversalAreReusesInEveryOrder() {
        UUID alice = api.fundedAccount(1_000_000);
        UUID bob = api.newAccount("CAD");
        String[] operations = {"/capture", "/release", "/reversal"};

        for (String first : operations) {
            for (String second : operations) {
                if (first.equals(second)) {
                    continue;
                }
                String key = Api.key();
                Function<String, String> path = suffix -> (suffix.equals("/reversal") ? "/transfers/" : "/holds/") + "%s" + suffix;
                UUID id = first.equals("/reversal")
                        ? api.transfer(alice, bob, 100).id()
                        : api.hold(alice, bob, 100).id();
                Res ok = api.post(path.apply(first).formatted(id), key, "");
                assertThat(ok.status()).as(first).isIn(200, 201);

                Res reused = api.post(path.apply(second).formatted(id), key, "");
                assertThat(reused.status()).as(first + " then " + second).isEqualTo(422);
                assertThat(reused.code()).as(first + " then " + second).isEqualTo("IDEMPOTENCY_KEY_REUSED");
            }
        }
        assertIntegrityOk();
    }
}
