package dev.ledger;

import dev.ledger.Dtos.AccountView;
import dev.ledger.Dtos.EntryView;
import dev.ledger.Dtos.HoldView;
import dev.ledger.Dtos.TransferView;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * All ledger rules, in plain SQL. The write methods (deposit ... release) must be called inside the
 * transaction opened by {@link Idempotency}; they take row locks that last until that transaction ends.
 */
@Service
public class LedgerService {

    private static final Map<String, UUID> EXTERNAL_ACCOUNT = Map.of(
            "CAD", UUID.fromString("00000000-0000-0000-0000-000000000001"),
            "USD", UUID.fromString("00000000-0000-0000-0000-000000000002"));

    /** An account row as it was when we locked it. */
    private record Account(UUID id, String currency, String type, long balance, long held) {
        boolean isCustomer() {
            return type.equals("CUSTOMER");
        }
    }

    private record TransferRow(UUID id, String kind, UUID fromAccountId, UUID toAccountId, long amountMinor,
                               String currency, UUID reversesTransferId, UUID holdId, Instant createdAt) {
        TransferView view() {
            return new TransferView(id, kind, fromAccountId, toAccountId, amountMinor, currency, reversesTransferId,
                    holdId, createdAt);
        }
    }

    private record HoldRow(UUID id, UUID from, UUID to, long amount, String currency, String status) {
    }

    private final JdbcClient db;

    public LedgerService(JdbcClient db) {
        this.db = db;
    }

    // ---------- reads ----------

    public AccountView createAccount(String name, String currency) {
        UUID id = UUID.randomUUID();
        db.sql("INSERT INTO accounts (id, name, currency, type) VALUES (?, ?, ?, 'CUSTOMER')")
                .params(id, name, currency).update();
        return getAccount(id);
    }

    public AccountView getAccount(UUID id) {
        return db.sql("SELECT id, name, currency, type, balance_minor, held_minor, created_at FROM accounts WHERE id = ?")
                .param(id)
                .query((rs, n) -> new AccountView(rs.getObject("id", UUID.class), rs.getString("name"),
                        rs.getString("currency"), rs.getString("type"), rs.getLong("balance_minor"),
                        rs.getLong("held_minor"), rs.getLong("balance_minor") - rs.getLong("held_minor"),
                        instant(rs, "created_at")))
                .optional()
                .orElseThrow(() -> accountNotFound(id));
    }

    public List<EntryView> entries(UUID accountId, int limit, Long beforeId) {
        getAccount(accountId); // 404 if unknown
        return db.sql("""
                SELECT id, transfer_id, account_id, amount_minor, balance_after_minor, created_at
                FROM entries
                WHERE account_id = ? AND (?::bigint IS NULL OR id < ?)
                ORDER BY id DESC LIMIT ?""")
                .params(accountId, beforeId, beforeId, limit)
                .query((rs, n) -> new EntryView(rs.getLong("id"), rs.getObject("transfer_id", UUID.class),
                        rs.getObject("account_id", UUID.class), rs.getLong("amount_minor"),
                        rs.getLong("balance_after_minor"), instant(rs, "created_at")))
                .list();
    }

    public TransferView getTransfer(UUID id) {
        TransferRow t = db.sql("""
                SELECT id, kind, from_account_id, to_account_id, amount_minor, currency,
                       reverses_transfer_id, hold_id, created_at
                FROM transfers WHERE id = ?""")
                .param(id)
                .query(LedgerService::transferRow)
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TRANSFER_NOT_FOUND", "No transfer " + id));
        return t.view();
    }

    // ---------- writes ----------

    public TransferView deposit(UUID accountId, long amount, String currency) {
        UUID external = EXTERNAL_ACCOUNT.get(currency);
        Map<UUID, Account> locked = lockInOrder(external, accountId);
        return move("DEPOSIT", locked.get(external), customer(locked.get(accountId)), amount, currency, null, null, false);
    }

    public TransferView withdraw(UUID accountId, long amount, String currency) {
        UUID external = EXTERNAL_ACCOUNT.get(currency);
        Map<UUID, Account> locked = lockInOrder(accountId, external);
        return move("WITHDRAWAL", customer(locked.get(accountId)), locked.get(external), amount, currency, null, null, false);
    }

    public TransferView transfer(UUID fromId, UUID toId, long amount, String currency) {
        sameAccountCheck(fromId, toId);
        Map<UUID, Account> locked = lockInOrder(fromId, toId);
        return move("TRANSFER", customer(locked.get(fromId)), customer(locked.get(toId)), amount, currency, null, null, false);
    }

    public TransferView reverse(UUID transferId) {
        // Lock the original first: a second reversal of the same transfer waits here, then sees the first one.
        TransferRow original = db.sql("""
                SELECT id, kind, from_account_id, to_account_id, amount_minor, currency,
                       reverses_transfer_id, hold_id, created_at
                FROM transfers WHERE id = ? FOR UPDATE""")
                .param(transferId)
                .query(LedgerService::transferRow)
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "TRANSFER_NOT_FOUND", "No transfer " + transferId));
        if (original.kind().equals("REVERSAL")) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "NOT_REVERSIBLE", "A reversal cannot be reversed");
        }
        boolean alreadyReversed = db.sql("SELECT EXISTS (SELECT 1 FROM transfers WHERE reverses_transfer_id = ?)")
                .param(transferId).query(Boolean.class).single();
        if (alreadyReversed) {
            throw new ApiException(HttpStatus.CONFLICT, "ALREADY_REVERSED", "Transfer " + transferId + " was already reversed");
        }
        // The reversal sends the money back: the original receiver is now the sender.
        Map<UUID, Account> locked = lockInOrder(original.toAccountId(), original.fromAccountId());
        return move("REVERSAL", locked.get(original.toAccountId()), locked.get(original.fromAccountId()),
                original.amountMinor(), original.currency(), transferId, null, false);
    }

    public HoldView placeHold(UUID fromId, UUID toId, long amount, String currency) {
        sameAccountCheck(fromId, toId);
        Map<UUID, Account> locked = lockInOrder(fromId, toId);
        Account from = customer(locked.get(fromId));
        Account to = customer(locked.get(toId));
        checkCurrency(from, to, currency);
        checkAvailable(from, amount);

        UUID id = UUID.randomUUID();
        db.sql("UPDATE accounts SET held_minor = held_minor + ? WHERE id = ?").params(amount, fromId).update();
        db.sql("""
                INSERT INTO holds (id, from_account_id, to_account_id, amount_minor, currency, status)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE')""")
                .params(id, fromId, toId, amount, currency).update();
        return getHold(id);
    }

    public TransferView capture(UUID holdId) {
        // Lock the hold first: a concurrent capture or release of the same hold waits here and then sees
        // it is no longer ACTIVE.
        HoldRow hold = lockActiveHold(holdId);
        Map<UUID, Account> locked = lockInOrder(hold.from(), hold.to());
        TransferView transfer = move("CAPTURE", locked.get(hold.from()), locked.get(hold.to()), hold.amount(),
                hold.currency(), null, hold.id(), true);
        db.sql("UPDATE holds SET status = 'CAPTURED', updated_at = now() WHERE id = ?").param(holdId).update();
        return transfer;
    }

    public HoldView release(UUID holdId) {
        HoldRow hold = lockActiveHold(holdId);
        lockAccount(hold.from()); // one account only, so no ordering question
        db.sql("UPDATE accounts SET held_minor = held_minor - ? WHERE id = ?").params(hold.amount(), hold.from()).update();
        db.sql("UPDATE holds SET status = 'RELEASED', updated_at = now() WHERE id = ?").param(holdId).update();
        return getHold(holdId);
    }

    // ---------- helpers ----------

    /**
     * Locks account rows FOR UPDATE, always in ascending id order. Every code path uses this, so two
     * transactions that need the same two accounts take the locks in the same order and cannot deadlock
     * (A to B and B to A at the same time would otherwise wait for each other forever).
     */
    private Map<UUID, Account> lockInOrder(UUID a, UUID b) {
        Map<UUID, Account> locked = new HashMap<>();
        for (UUID id : a.compareTo(b) <= 0 ? List.of(a, b) : List.of(b, a)) {
            if (!locked.containsKey(id)) {
                locked.put(id, lockAccount(id));
            }
        }
        return locked;
    }

    private Account lockAccount(UUID id) {
        return db.sql("SELECT id, currency, type, balance_minor, held_minor FROM accounts WHERE id = ? FOR UPDATE")
                .param(id)
                .query((rs, n) -> new Account(rs.getObject("id", UUID.class), rs.getString("currency"),
                        rs.getString("type"), rs.getLong("balance_minor"), rs.getLong("held_minor")))
                .optional()
                .orElseThrow(() -> accountNotFound(id));
    }

    private HoldRow lockActiveHold(UUID holdId) {
        HoldRow hold = db.sql("SELECT id, from_account_id, to_account_id, amount_minor, currency, status FROM holds WHERE id = ? FOR UPDATE")
                .param(holdId)
                .query((rs, n) -> new HoldRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), rs.getLong(4), rs.getString(5), rs.getString(6)))
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "HOLD_NOT_FOUND", "No hold " + holdId));
        if (!hold.status().equals("ACTIVE")) {
            throw new ApiException(HttpStatus.CONFLICT, "HOLD_NOT_ACTIVE", "Hold " + holdId + " is " + hold.status());
        }
        return hold;
    }

    /**
     * Checks the rules, writes the transfer and its two entries, and updates both balances.
     * Both accounts must already be locked. When capturing a hold, fromHeld is true: the amount stops
     * being held and leaves the balance in the same step, so the available-money check is skipped
     * (it was done when the hold was placed).
     */
    private TransferView move(String kind, Account from, Account to, long amount, String currency,
                              UUID reverses, UUID holdId, boolean fromHeld) {
        checkCurrency(from, to, currency);
        if (!fromHeld) {
            checkAvailable(from, amount);
        }

        UUID id = UUID.randomUUID();
        Instant createdAt = db.sql("""
                INSERT INTO transfers (id, kind, from_account_id, to_account_id, amount_minor, currency,
                                       reverses_transfer_id, hold_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING created_at""")
                .params(id, kind, from.id(), to.id(), amount, currency, reverses, holdId)
                .query(OffsetDateTime.class).single().toInstant();

        db.sql("UPDATE accounts SET balance_minor = balance_minor - ?, held_minor = held_minor - ? WHERE id = ?")
                .params(amount, fromHeld ? amount : 0, from.id()).update();
        db.sql("UPDATE accounts SET balance_minor = balance_minor + ? WHERE id = ?")
                .params(amount, to.id()).update();

        insertEntry(id, from.id(), -amount, from.balance() - amount);
        insertEntry(id, to.id(), amount, to.balance() + amount);
        return new TransferView(id, kind, from.id(), to.id(), amount, currency, reverses, holdId, createdAt);
    }

    private void insertEntry(UUID transferId, UUID accountId, long amount, long balanceAfter) {
        db.sql("INSERT INTO entries (transfer_id, account_id, amount_minor, balance_after_minor) VALUES (?, ?, ?, ?)")
                .params(transferId, accountId, amount, balanceAfter).update();
    }

    private HoldView getHold(UUID id) {
        return db.sql("SELECT id, from_account_id, to_account_id, amount_minor, currency, status, created_at, updated_at FROM holds WHERE id = ?")
                .param(id)
                .query((rs, n) -> new HoldView(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), rs.getLong(4), rs.getString(5), rs.getString(6),
                        instant(rs, "created_at"), instant(rs, "updated_at")))
                .single();
    }

    private static void sameAccountCheck(UUID from, UUID to) {
        if (from.equals(to)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "SAME_ACCOUNT", "Cannot move money to the same account");
        }
    }

    private static void checkCurrency(Account from, Account to, String currency) {
        if (!from.currency().equals(currency) || !to.currency().equals(currency)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "CURRENCY_MISMATCH",
                    "Both accounts and the request must use the same currency");
        }
    }

    /** Held money cannot be spent. EXTERNAL stands for the outside world and may go negative. */
    private static void checkAvailable(Account from, long amount) {
        if (from.isCustomer() && from.balance() - from.held() < amount) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INSUFFICIENT_FUNDS", "Not enough available money");
        }
    }

    /** The EXTERNAL accounts are internal plumbing; the customer endpoints treat them as not found. */
    private static Account customer(Account account) {
        if (!account.isCustomer()) {
            throw accountNotFound(account.id());
        }
        return account;
    }

    private static ApiException accountNotFound(UUID id) {
        return new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND", "No account " + id);
    }

    private static TransferRow transferRow(ResultSet rs, int n) throws SQLException {
        return new TransferRow(rs.getObject("id", UUID.class), rs.getString("kind"),
                rs.getObject("from_account_id", UUID.class), rs.getObject("to_account_id", UUID.class),
                rs.getLong("amount_minor"), rs.getString("currency"),
                rs.getObject("reverses_transfer_id", UUID.class), rs.getObject("hold_id", UUID.class),
                instant(rs, "created_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }
}
