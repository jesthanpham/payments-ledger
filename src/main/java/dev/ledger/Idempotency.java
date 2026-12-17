package dev.ledger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs one money request as a single database transaction: claim the idempotency key, do the work, store the
 * response on the key. The HTTP response is only built after execute() returns, i.e. after COMMIT.
 * TransactionTemplate is used instead of @Transactional because a self-invoked @Transactional method is not
 * proxied and would silently run without a transaction.
 */
@Component
public class Idempotency {

    /** What the work produced: the HTTP status and the object to send as JSON. */
    public record Outcome(int status, Object body) {
    }

    private record Reply(int status, String body, boolean replayed) {
    }

    private record StoredKey(String requestHash, int status, String body) {
    }

    private final JdbcClient db;
    private final JsonMapper json;
    private final TransactionTemplate tx;

    public Idempotency(JdbcClient db, JsonMapper json, PlatformTransactionManager txManager) {
        this.db = db;
        this.json = json;
        this.tx = new TransactionTemplate(txManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public ResponseEntity<String> run(String key, String requestHash, Supplier<Outcome> work) {
        if (key == null || key.isEmpty() || key.length() > 128) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED",
                    "Idempotency-Key header is required (1 to 128 characters)");
        }
        // Any exception thrown inside rolls the whole transaction back, including the key row,
        // so a failed request is not remembered. A failure of the COMMIT itself also surfaces from here.
        Reply reply = tx.execute(status -> claimAndRun(key, requestHash, work));

        ResponseEntity.BodyBuilder response = ResponseEntity.status(reply.status()).contentType(MediaType.APPLICATION_JSON);
        if (reply.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return response.body(reply.body());
    }

    private Reply claimAndRun(String key, String requestHash, Supplier<Outcome> work) {
        // If another request holds the same key and has not committed yet, this INSERT blocks until it
        // commits (we then see a conflict and replay) or rolls back (we then insert and do the work).
        int inserted = db.sql("""
                INSERT INTO idempotency_keys (key, request_hash) VALUES (?, ?)
                ON CONFLICT (key) DO NOTHING""")
                .params(key, requestHash).update();

        if (inserted == 0) {
            StoredKey stored = db.sql("""
                    SELECT request_hash, response_status, response_body::text
                    FROM idempotency_keys WHERE key = ?""")
                    .param(key)
                    .query((rs, n) -> new StoredKey(rs.getString(1), rs.getInt(2), rs.getString(3)))
                    .single();
            if (!stored.requestHash().equals(requestHash)) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED",
                        "This Idempotency-Key was already used for a different request");
            }
            return new Reply(stored.status(), stored.body(), true);
        }

        Outcome outcome = work.get();
        String body = json.writeValueAsString(outcome.body());
        db.sql("UPDATE idempotency_keys SET response_status = ?, response_body = ?::jsonb WHERE key = ?")
                .params(outcome.status(), body, key).update();
        return new Reply(outcome.status(), body, false);
    }

    /** Fingerprint of the operation, path ids and parsed fields (not the raw JSON text). */
    public static String hash(Object... parts) {
        StringBuilder text = new StringBuilder();
        for (Object part : parts) {
            text.append(part).append('|');
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
