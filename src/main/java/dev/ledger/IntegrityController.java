package dev.ledger;

import dev.ledger.Dtos.Check;
import dev.ledger.Dtos.IntegrityReport;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Re-checks invariants 1 to 4, and that entries fit their transfer and running balance, straight from the tables. Each query counts the rows that break a rule. */
@RestController
public class IntegrityController {

    private static final Map<String, String> CHECKS = new LinkedHashMap<>();

    static {
        CHECKS.put("entries_sum_to_zero_per_currency", """
                SELECT count(*) FROM (
                    SELECT a.currency FROM entries e JOIN accounts a ON a.id = e.account_id
                    GROUP BY a.currency HAVING sum(e.amount_minor) <> 0) v""");
        CHECKS.put("entries_sum_to_zero_per_transfer", """
                SELECT count(*) FROM (
                    SELECT t.id FROM transfers t LEFT JOIN entries e ON e.transfer_id = t.id
                    GROUP BY t.id HAVING count(e.id) <> 2 OR COALESCE(sum(e.amount_minor), 0) <> 0) v""");
        CHECKS.put("balance_equals_sum_of_entries", """
                SELECT count(*) FROM accounts a
                WHERE a.balance_minor <> COALESCE((SELECT sum(e.amount_minor) FROM entries e WHERE e.account_id = a.id), 0)""");
        CHECKS.put("customer_available_not_negative", """
                SELECT count(*) FROM accounts WHERE type = 'CUSTOMER' AND balance_minor - held_minor < 0""");
        CHECKS.put("held_equals_sum_of_active_holds", """
                SELECT count(*) FROM accounts a
                WHERE a.held_minor <> COALESCE((SELECT sum(h.amount_minor) FROM holds h
                                                WHERE h.from_account_id = a.id AND h.status = 'ACTIVE'), 0)""");
        CHECKS.put("entries_match_their_transfer", """
                SELECT count(*) FROM entries e JOIN transfers t ON t.id = e.transfer_id
                WHERE NOT ((e.account_id = t.from_account_id AND e.amount_minor = -t.amount_minor)
                        OR (e.account_id = t.to_account_id AND e.amount_minor = t.amount_minor))""");
        // Entry ids follow the order of the account's changes, because they are handed out while its row is locked.
        CHECKS.put("balance_after_equals_running_sum", """
                SELECT count(*) FROM (
                    SELECT balance_after_minor, sum(amount_minor) OVER (PARTITION BY account_id ORDER BY id) AS running
                    FROM entries) v
                WHERE balance_after_minor <> running""");
    }

    private final JdbcClient db;
    private final TransactionTemplate tx;

    public IntegrityController(JdbcClient db, PlatformTransactionManager txManager) {
        this.db = db;
        // One snapshot for all checks: otherwise a transfer committing between two queries
        // would look like a violation. Read-only, so it blocks nothing.
        this.tx = new TransactionTemplate(txManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.tx.setReadOnly(true);
    }

    @GetMapping("/integrity")
    IntegrityReport integrity() {
        List<Check> checks = tx.execute(status -> CHECKS.entrySet().stream()
                .map(c -> new Check(c.getKey(), db.sql(c.getValue()).query(Long.class).single()))
                .toList());
        return new IntegrityReport(checks.stream().allMatch(c -> c.violations() == 0), checks);
    }
}
