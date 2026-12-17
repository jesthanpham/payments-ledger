package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.ledger.Api.Res;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Every test releases all threads at once through a start gate, so the requests really overlap. */
class ConcurrencyTest extends IntegrationTest {

    @Test
    void manyRequestsWithTheSameKeyMoveMoneyOnce() {
        UUID alice = api.newAccount("CAD");
        String key = Api.key();
        String body = Api.amountBody(alice, 1_000, "CAD");

        List<Res> results = parallel(30, i -> api.post("/deposits", key, body));

        assertThat(results).allSatisfy(r -> assertThat(r.status()).isEqualTo(201));
        Set<UUID> transferIds = results.stream().map(Res::id).collect(Collectors.toSet());
        assertThat(transferIds).hasSize(1);
        assertThat(results.stream().map(Res::json).distinct()).hasSize(1);
        assertThat(results.stream().filter(Res::replayed).count()).isEqualTo(29);

        assertThat(api.balance(alice)).isEqualTo(1_000);
        assertThat(api.get("/accounts/" + alice + "/entries").json()).hasSize(1);
        assertThat(db.sql("SELECT count(*) FROM transfers WHERE id = ?").param(transferIds.iterator().next())
                .query(Long.class).single()).isEqualTo(1);
        assertIntegrityOk();
    }

    @Test
    void manyRequestsWithTheSameKeyThatFailAreAllJudgedAfresh() {
        UUID alice = api.newAccount("CAD"); // no money: every attempt fails and rolls back
        UUID bob = api.newAccount("CAD");
        String key = Api.key();
        List<Res> results = parallel(20, i -> api.transfer(key, alice, bob, 100));
        assertThat(results).allSatisfy(r -> assertThat(r.code()).isEqualTo("INSUFFICIENT_FUNDS"));
        assertThat(db.sql("SELECT count(*) FROM idempotency_keys WHERE key = ?").param(key).query(Long.class).single()).isZero();
    }

    @Test
    void drainingOneAccountNeverOverdrawsAndExactlyTheAffordableTransfersSucceed() {
        UUID source = api.fundedAccount(1_050); // affords ten transfers of 100, with 50 left over
        UUID target = api.newAccount("CAD");

        List<Res> results = parallel(40, i -> api.transfer(source, target, 100));

        long succeeded = results.stream().filter(r -> r.status() == 201).count();
        long refused = results.stream().filter(r -> r.status() == 422 && r.code().equals("INSUFFICIENT_FUNDS")).count();
        assertThat(succeeded).isEqualTo(10);
        assertThat(refused).isEqualTo(30);
        assertThat(api.balance(source)).isEqualTo(50);
        assertThat(api.balance(target)).isEqualTo(1_000);
        assertThat(api.get("/accounts/" + source + "/entries?limit=200").json()).hasSize(11);
        assertIntegrityOk();
    }

    @Test
    void drainingWithAMixOfWithdrawalsTransfersAndHoldsNeverOverdraws() {
        UUID source = api.fundedAccount(1_000);
        UUID target = api.newAccount("CAD");

        List<Res> results = parallel(45, i -> switch (i % 3) {
            case 0 -> api.transfer(source, target, 100);
            case 1 -> api.post("/withdrawals", Api.key(), Api.amountBody(source, 100, "CAD"));
            default -> api.hold(source, target, 100);
        });

        assertThat(results).allSatisfy(r -> assertThat(r.status()).isIn(201, 422));
        long succeeded = results.stream().filter(r -> r.status() == 201).count();
        assertThat(succeeded).isEqualTo(10);
        assertThat(api.available(source)).isZero();
        assertThat(api.balance(source)).isGreaterThanOrEqualTo(0);
        assertIntegrityOk();
    }

    @Test
    void oppositeDirectionTransfersDoNotDeadlock() {
        UUID a = api.fundedAccount(1_000_000);
        UUID b = api.fundedAccount(1_000_000);

        List<Res> results = assertTimeoutPreemptively(Duration.ofSeconds(90), () -> parallel(24, i -> {
            Res last = null;
            for (int n = 0; n < 15; n++) {
                last = (i % 2 == 0) ? api.transfer(a, b, 1) : api.transfer(b, a, 1);
                if (last.status() != 201) {
                    return last;
                }
            }
            return last;
        }));

        assertThat(results).allSatisfy(r -> assertThat(r.status()).as(r.raw()).isEqualTo(201));
        // 12 threads send 15 each way, so the totals cancel out
        assertThat(api.balance(a)).isEqualTo(1_000_000);
        assertThat(api.balance(b)).isEqualTo(1_000_000);
        assertThat(api.get("/accounts/" + a + "/entries?limit=1").json().get(0).path("id").asLong()).isPositive();
        assertIntegrityOk();
    }

    @Test
    void captureAndReleaseRacingOnTheSameHoldOnlyOneWins() {
        UUID alice = api.fundedAccount(100_000);
        UUID bob = api.newAccount("CAD");

        for (int round = 0; round < 5; round++) {
            UUID hold = api.hold(alice, bob, 1_000).id();
            List<Res> results = parallel(8, i -> i % 2 == 0
                    ? api.post("/holds/" + hold + "/capture", Api.key(), "")
                    : api.post("/holds/" + hold + "/release", Api.key(), ""));

            long winners = results.stream().filter(r -> r.status() == 200 || r.status() == 201).count();
            long losers = results.stream().filter(r -> r.status() == 409 && r.code().equals("HOLD_NOT_ACTIVE")).count();
            assertThat(winners).isEqualTo(1);
            assertThat(losers).isEqualTo(7);

            String status = db.sql("SELECT status FROM holds WHERE id = ?").param(hold).query(String.class).single();
            long captures = db.sql("SELECT count(*) FROM transfers WHERE hold_id = ?").param(hold).query(Long.class).single();
            assertThat(captures).isEqualTo(status.equals("CAPTURED") ? 1 : 0);
        }
        assertThat(api.held(alice)).isZero();
        assertThat(api.balance(alice) + api.balance(bob)).isEqualTo(100_000);
        assertIntegrityOk();
    }

    @Test
    void doubleReversalOnlyOneWins() {
        UUID alice = api.fundedAccount(10_000);
        UUID bob = api.newAccount("CAD");
        UUID transfer = api.transfer(alice, bob, 4_000).id();

        List<Res> results = parallel(12, i -> api.post("/transfers/" + transfer + "/reversal", Api.key(), ""));

        assertThat(results.stream().filter(r -> r.status() == 201).count()).isEqualTo(1);
        assertThat(results.stream().filter(r -> r.status() == 409 && r.code().equals("ALREADY_REVERSED")).count())
                .isEqualTo(11);
        assertThat(api.balance(alice)).isEqualTo(10_000);
        assertThat(api.balance(bob)).isZero();
        assertThat(db.sql("SELECT count(*) FROM transfers WHERE reverses_transfer_id = ?").param(transfer)
                .query(Long.class).single()).isEqualTo(1);
        assertIntegrityOk();
    }
}
