package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledger.Api.Res;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

class IntegrityTest extends IntegrationTest {

    @Autowired
    PlatformTransactionManager txManager;

    @Test
    void aHealthyLedgerReportsNoViolations() {
        UUID alice = api.fundedAccount(5_000);
        UUID bob = api.newAccount("CAD");
        api.transfer(alice, bob, 1_000);
        api.hold(alice, bob, 500);

        Res r = api.get("/integrity");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().path("ok").asBoolean()).isTrue();
        assertThat(r.json().path("checks")).hasSize(7);
        for (JsonNode check : r.json().path("checks")) {
            assertThat(check.path("violations").asLong()).as(check.path("name").asString()).isZero();
        }
    }

    @Test
    void aTamperedBalanceIsReported() {
        UUID alice = api.fundedAccount(5_000);
        assertIntegrityOk();

        db.sql("UPDATE accounts SET balance_minor = balance_minor + 7 WHERE id = ?").param(alice).update();
        try {
            Res r = api.get("/integrity");
            assertThat(r.status()).isEqualTo(200); // 200 either way
            assertThat(r.json().path("ok").asBoolean()).isFalse();
            assertThat(violations(r, "balance_equals_sum_of_entries")).isEqualTo(1);
        } finally {
            db.sql("UPDATE accounts SET balance_minor = balance_minor - 7 WHERE id = ?").param(alice).update();
        }
        assertIntegrityOk();
    }

    @Test
    void aTamperedHeldAmountIsReported() {
        UUID alice = api.fundedAccount(5_000);
        db.sql("UPDATE accounts SET held_minor = 10 WHERE id = ?").param(alice).update();
        try {
            Res r = api.get("/integrity");
            assertThat(r.json().path("ok").asBoolean()).isFalse();
            assertThat(violations(r, "held_equals_sum_of_active_holds")).isEqualTo(1);
        } finally {
            db.sql("UPDATE accounts SET held_minor = 0 WHERE id = ?").param(alice).update();
        }
        assertIntegrityOk();
    }

    @Test
    void entriesThatDoNotSumToZeroAreReported() {
        UUID alice = api.fundedAccount(5_000);
        UUID bob = api.newAccount("CAD");
        UUID transferId = UUID.randomUUID();

        // Switching off triggers (superuser only) is the only way to get bad rows past the database guards.
        tamper(() -> {
            db.sql("INSERT INTO transfers (id, kind, from_account_id, to_account_id, amount_minor, currency) VALUES (?, 'TRANSFER', ?, ?, 10, 'CAD')")
                    .params(transferId, alice, bob).update();
            db.sql("INSERT INTO entries (transfer_id, account_id, amount_minor, balance_after_minor) VALUES (?, ?, -10, 4990)")
                    .params(transferId, alice).update();
            db.sql("UPDATE accounts SET balance_minor = 4990 WHERE id = ?").param(alice).update();
        });
        try {
            Res r = api.get("/integrity");
            assertThat(r.json().path("ok").asBoolean()).isFalse();
            assertThat(violations(r, "entries_sum_to_zero_per_transfer")).isEqualTo(1);
            assertThat(violations(r, "entries_sum_to_zero_per_currency")).isEqualTo(1);
            assertThat(violations(r, "balance_equals_sum_of_entries")).isZero();
        } finally {
            tamper(() -> {
                db.sql("DELETE FROM entries WHERE transfer_id = ?").param(transferId).update();
                db.sql("DELETE FROM transfers WHERE id = ?").param(transferId).update();
                db.sql("UPDATE accounts SET balance_minor = 5000 WHERE id = ?").param(alice).update();
            });
        }
        assertIntegrityOk();
    }

    @Test
    void aTamperedRunningBalanceIsReported() {
        UUID alice = api.fundedAccount(5_000);
        tamper(() -> db.sql("UPDATE entries SET balance_after_minor = 4999 WHERE account_id = ?").param(alice).update());
        try {
            Res r = api.get("/integrity");
            assertThat(r.json().path("ok").asBoolean()).isFalse();
            assertThat(violations(r, "balance_after_equals_running_sum")).isEqualTo(1);
            assertThat(violations(r, "balance_equals_sum_of_entries")).isZero();
        } finally {
            tamper(() -> db.sql("UPDATE entries SET balance_after_minor = 5000 WHERE account_id = ?").param(alice).update());
        }
        assertIntegrityOk();
    }

    @Test
    void entriesThatDoNotMatchTheirTransferAreReported() {
        UUID alice = api.fundedAccount(5_000);
        UUID bob = api.newAccount("CAD");
        UUID transferId = api.transfer(alice, bob, 1_000).id();
        // the entries still sum to zero and still explain the balances; only the transfer row tells another story
        tamper(() -> db.sql("UPDATE transfers SET amount_minor = 999 WHERE id = ?").param(transferId).update());
        try {
            Res r = api.get("/integrity");
            assertThat(r.json().path("ok").asBoolean()).isFalse();
            assertThat(violations(r, "entries_match_their_transfer")).isEqualTo(2);
            assertThat(violations(r, "entries_sum_to_zero_per_transfer")).isZero();
        } finally {
            tamper(() -> db.sql("UPDATE transfers SET amount_minor = 1000 WHERE id = ?").param(transferId).update());
        }
        assertIntegrityOk();
    }

    private long violations(Res report, String name) {
        for (JsonNode check : report.json().path("checks")) {
            if (check.path("name").asString().equals(name)) {
                return check.path("violations").asLong();
            }
        }
        throw new AssertionError("no check named " + name);
    }

    private void tamper(Runnable work) {
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            db.sql("SET LOCAL session_replication_role = replica").update();
            work.run();
        });
    }
}
