package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The database itself must refuse what the application should never do, even through direct SQL. */
class DatabaseGuardsTest extends IntegrationTest {

    @Autowired
    PlatformTransactionManager txManager;

    @Test
    void entriesCannotBeUpdatedOrDeletedOrTruncated() {
        api.fundedAccount(500);
        assertThatThrownBy(() -> db.sql("UPDATE entries SET amount_minor = amount_minor + 1").update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> db.sql("DELETE FROM entries").update()).hasMessageContaining("append-only");
        assertThatThrownBy(() -> db.sql("TRUNCATE entries").update()).hasMessageContaining("append-only");
        assertThat(db.sql("SELECT count(*) FROM entries").query(Long.class).single()).isPositive();
    }

    @Test
    void transfersCannotBeUpdatedOrDeletedOrTruncated() {
        api.fundedAccount(500);
        assertThatThrownBy(() -> db.sql("UPDATE transfers SET amount_minor = amount_minor + 1").update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> db.sql("DELETE FROM transfers").update()).hasMessageContaining("append-only");
        assertThatThrownBy(() -> db.sql("TRUNCATE transfers").update()).isNotNull();
        assertThatThrownBy(() -> db.sql("TRUNCATE transfers CASCADE").update()).hasMessageContaining("append-only");
        assertThat(db.sql("SELECT count(*) FROM transfers").query(Long.class).single()).isPositive();
    }

    @Test
    void aTransferWithOneEntryIsRejectedAtCommit() {
        UUID a = api.fundedAccount(1_000);
        UUID b = api.newAccount("CAD");
        UUID transferId = UUID.randomUUID();
        assertThatThrownBy(() -> inTransaction(() -> {
            insertTransfer(transferId, a, b, 100);
            insertEntry(transferId, a, -100);
        })).hasStackTraceContaining("exactly two entries");
        assertNothingPersisted(transferId);
    }

    @Test
    void aTransferWhoseEntriesDoNotSumToZeroIsRejectedAtCommit() {
        UUID a = api.fundedAccount(1_000);
        UUID b = api.newAccount("CAD");
        UUID transferId = UUID.randomUUID();
        assertThatThrownBy(() -> inTransaction(() -> {
            insertTransfer(transferId, a, b, 100);
            insertEntry(transferId, a, -100);
            insertEntry(transferId, b, 99);
        })).hasStackTraceContaining("summing to zero");
        assertNothingPersisted(transferId);
    }

    @Test
    void aTransferWithThreeEntriesOrNoEntriesIsRejectedAtCommit() {
        UUID a = api.fundedAccount(1_000);
        UUID b = api.newAccount("CAD");
        UUID three = UUID.randomUUID();
        assertThatThrownBy(() -> inTransaction(() -> {
            insertTransfer(three, a, b, 100);
            insertEntry(three, a, -100);
            insertEntry(three, b, 60);
            insertEntry(three, b, 40);
        })).hasStackTraceContaining("exactly two entries");
        assertNothingPersisted(three);

        UUID none = UUID.randomUUID();
        assertThatThrownBy(() -> inTransaction(() -> insertTransfer(none, a, b, 100)))
                .hasStackTraceContaining("exactly two entries");
        assertNothingPersisted(none);
    }

    @Test
    void entriesOnOtherAccountsThanTheTransferAreRejectedAtCommit() {
        UUID a = api.fundedAccount(1_000);
        UUID b = api.newAccount("CAD");
        UUID stranger = api.newAccount("CAD");
        UUID transferId = UUID.randomUUID();
        assertThatThrownBy(() -> inTransaction(() -> {
            insertTransfer(transferId, a, b, 100);
            insertEntry(transferId, a, -100);
            insertEntry(transferId, stranger, 100);
        })).hasStackTraceContaining("do not match");
        assertNothingPersisted(transferId);
    }

    @Test
    void entriesForAnotherAmountThanTheTransferAreRejectedAtCommit() {
        UUID a = api.fundedAccount(1_000);
        UUID b = api.newAccount("CAD");
        UUID transferId = UUID.randomUUID();
        assertThatThrownBy(() -> inTransaction(() -> {
            insertTransfer(transferId, a, b, 100);
            insertEntry(transferId, a, -7);
            insertEntry(transferId, b, 7);
        })).hasStackTraceContaining("do not match");
        assertNothingPersisted(transferId);
    }

    @Test
    void entriesInTheWrongDirectionAreRejectedAtCommit() {
        UUID a = api.fundedAccount(1_000);
        UUID b = api.newAccount("CAD");
        UUID transferId = UUID.randomUUID();
        assertThatThrownBy(() -> inTransaction(() -> {
            insertTransfer(transferId, a, b, 100);
            insertEntry(transferId, a, 100);
            insertEntry(transferId, b, -100);
        })).hasStackTraceContaining("do not match");
        assertNothingPersisted(transferId);
    }

    @Test
    void aBalancedTransferInsertedByHandIsAccepted() {
        // proves the rejections above are about balance, not about the way the test inserts rows
        UUID a = api.fundedAccount(1_000);
        UUID b = api.newAccount("CAD");
        UUID transferId = UUID.randomUUID();
        inTransaction(() -> {
            insertTransfer(transferId, a, b, 100);
            // keep the balances and running balances true as well, so later integrity checks stay green
            insertEntry(transferId, a, -100, 900);
            insertEntry(transferId, b, 100, 100);
            db.sql("UPDATE accounts SET balance_minor = balance_minor - 100 WHERE id = ?").param(a).update();
            db.sql("UPDATE accounts SET balance_minor = balance_minor + 100 WHERE id = ?").param(b).update();
        });
        assertThat(db.sql("SELECT count(*) FROM transfers WHERE id = ?").param(transferId).query(Long.class).single()).isEqualTo(1);
        assertIntegrityOk();
    }

    @Test
    void accountConstraintsRefuseOverdraftsAndSecondExternalAccounts() {
        UUID a = api.fundedAccount(100);
        assertThatThrownBy(() -> db.sql("UPDATE accounts SET balance_minor = 99 , held_minor = 100 WHERE id = ?").param(a).update())
                .hasMessageContaining("available_not_negative");
        assertThatThrownBy(() -> db.sql("UPDATE accounts SET held_minor = -1 WHERE id = ?").param(a).update()).isNotNull();
        assertThatThrownBy(() -> db.sql("UPDATE accounts SET balance_minor = -1 WHERE id = ?").param(a).update()).isNotNull();
        assertThatThrownBy(() -> db.sql(
                "INSERT INTO accounts (id, name, currency, type) VALUES (?, 'second', 'CAD', 'EXTERNAL')")
                .param(UUID.randomUUID()).update()).hasMessageContaining("one_external_per_currency");
    }

    private void inTransaction(Runnable work) {
        new TransactionTemplate(txManager).executeWithoutResult(status -> work.run());
    }

    private void insertTransfer(UUID id, UUID from, UUID to, long amount) {
        db.sql("INSERT INTO transfers (id, kind, from_account_id, to_account_id, amount_minor, currency) VALUES (?, 'TRANSFER', ?, ?, ?, 'CAD')")
                .params(id, from, to, amount).update();
    }

    /** For rows that must be rejected, so the running balance does not matter. */
    private void insertEntry(UUID transferId, UUID account, long amount) {
        insertEntry(transferId, account, amount, 0);
    }

    private void insertEntry(UUID transferId, UUID account, long amount, long balanceAfter) {
        db.sql("INSERT INTO entries (transfer_id, account_id, amount_minor, balance_after_minor) VALUES (?, ?, ?, ?)")
                .params(transferId, account, amount, balanceAfter).update();
    }

    private void assertNothingPersisted(UUID transferId) {
        assertThat(db.sql("SELECT count(*) FROM transfers WHERE id = ?").param(transferId).query(Long.class).single()).isZero();
        assertThat(db.sql("SELECT count(*) FROM entries WHERE transfer_id = ?").param(transferId).query(Long.class).single()).isZero();
    }
}
