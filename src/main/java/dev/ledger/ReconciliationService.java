package dev.ledger;

import dev.ledger.Reconciler.BankRow;
import dev.ledger.Reconciler.LedgerRow;
import dev.ledger.Reconciler.Mismatch;
import dev.ledger.Reconciler.Result;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Reads one day of the ledger, compares it with the bank file, and stores the result. Never moves money. */
@Service
public class ReconciliationService {

    public record ItemView(String type, String reference, String ledgerValue, String bankValue, String likelyCause) {
    }

    public record RunView(UUID id, LocalDate date, Instant createdAt, int ledgerRows, int bankRows, int matched,
                          List<ItemView> items) {
    }

    private final JdbcClient db;
    private final Clock clock;
    private final TransactionTemplate readSnapshot;
    private final TransactionTemplate write;

    public ReconciliationService(JdbcClient db, Clock clock, PlatformTransactionManager txManager) {
        this.db = db;
        this.clock = clock;
        // Read-only REPEATABLE READ: every query below sees the same moment, even while transfers keep committing.
        this.readSnapshot = new TransactionTemplate(txManager);
        this.readSnapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.readSnapshot.setReadOnly(true);
        this.write = new TransactionTemplate(txManager);
    }

    public RunView reconcile(LocalDate date, byte[] file) {
        // The day must be over, or transfers could still arrive and everything would look "missing".
        if (!date.isBefore(clock.instant().atZone(ZoneOffset.UTC).toLocalDate())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "date must be before today (UTC): the day is not over yet");
        }
        List<BankRow> bank = BankFileParser.parse(file);

        Result result = readSnapshot.execute(status -> {
            List<LedgerRow> ledger = ledgerRows(date);
            return Reconciler.compare(date, ledger, bank, otherDayTransfers(date, ledger, bank));
        });
        return store(date, result);
    }

    public RunView get(UUID id) {
        RunView run = db.sql("SELECT id, run_date, created_at, ledger_rows, bank_rows, matched FROM reconciliation_runs WHERE id = ?")
                .param(id)
                .query((rs, n) -> new RunView(rs.getObject("id", UUID.class), rs.getObject("run_date", LocalDate.class),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant(), rs.getInt("ledger_rows"),
                        rs.getInt("bank_rows"), rs.getInt("matched"), List.of()))
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RECONCILIATION_NOT_FOUND",
                        "No reconciliation run " + id));
        List<ItemView> items = db.sql("""
                SELECT type, reference, ledger_value, bank_value, likely_cause
                FROM reconciliation_items WHERE run_id = ? ORDER BY id""")
                .param(id)
                .query((rs, n) -> new ItemView(rs.getString("type"), rs.getString("reference"),
                        rs.getString("ledger_value"), rs.getString("bank_value"), rs.getString("likely_cause")))
                .list();
        return new RunView(run.id(), run.date(), run.createdAt(), run.ledgerRows(), run.bankRows(), run.matched(), items);
    }

    /** One statement, so the day's rows are one consistent snapshot. The range is half-open and in UTC, whatever the session time zone. */
    private List<LedgerRow> ledgerRows(LocalDate date) {
        OffsetDateTime from = date.atStartOfDay().atOffset(ZoneOffset.UTC);
        return db.sql("""
                SELECT id, kind, amount_minor, currency, created_at FROM transfers
                WHERE kind IN ('DEPOSIT', 'WITHDRAWAL') AND created_at >= ? AND created_at < ?
                ORDER BY created_at, id""")
                .params(from, from.plusDays(1))
                .query((rs, n) -> new LedgerRow(rs.getObject("id", UUID.class).toString(), rs.getString("kind"),
                        rs.getLong("amount_minor"), rs.getString("currency"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    /** Bank references that are not in this day's ledger but are real deposits or withdrawals of ours from another UTC day. */
    private Map<String, LocalDate> otherDayTransfers(LocalDate date, List<LedgerRow> ledger, List<BankRow> bank) {
        Set<String> inLedger = new HashSet<>();
        for (LedgerRow row : ledger) {
            inLedger.add(Reconciler.key(row.reference()));
        }
        Set<String> candidates = new HashSet<>();
        for (BankRow row : bank) {
            String key = Reconciler.key(row.reference());
            if (Reconciler.isUuid(key) && !inLedger.contains(key)) {
                candidates.add(key);
            }
        }
        Map<String, LocalDate> found = new HashMap<>();
        if (candidates.isEmpty()) {
            return found;
        }
        db.sql("SELECT id, (created_at AT TIME ZONE 'UTC')::date AS day FROM transfers WHERE kind IN ('DEPOSIT', 'WITHDRAWAL') AND id = ANY (?::uuid[])")
                .param(candidates.toArray(new String[0]))
                .query((rs, n) -> {
                    found.put(rs.getObject("id", UUID.class).toString(), rs.getObject("day", LocalDate.class));
                    return null;
                })
                .list();
        return found;
    }

    private RunView store(LocalDate date, Result result) {
        UUID id = UUID.randomUUID();
        write.executeWithoutResult(status -> {
            db.sql("""
                    INSERT INTO reconciliation_runs (id, run_date, created_at, ledger_rows, bank_rows, matched)
                    VALUES (?, ?, ?, ?, ?, ?)""")
                    .params(id, date, clock.instant().atOffset(ZoneOffset.UTC), result.ledgerRows(), result.bankRows(),
                            result.matched())
                    .update();
            for (Mismatch m : result.mismatches()) {
                db.sql("""
                        INSERT INTO reconciliation_items (run_id, type, reference, ledger_value, bank_value, likely_cause)
                        VALUES (?, ?, ?, ?, ?, ?)""")
                        .params(id, m.type().name(), m.reference(), m.ledgerValue(), m.bankValue(), m.likelyCause())
                        .update();
            }
        });
        return get(id);
    }
}
