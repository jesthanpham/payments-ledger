package dev.ledger;

import dev.ledger.Dtos.AccountAmountRequest;
import dev.ledger.Dtos.TwoAccountRequest;
import dev.ledger.Idempotency.Outcome;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Every endpoint that moves money. Each one hands its work to {@link Idempotency}, which runs it in one
 * transaction. The hash identifies "the same request": operation name, path ids and parsed fields.
 */
@RestController
public class MoneyController {

    private static final String KEY = "Idempotency-Key";

    private final LedgerService ledger;
    private final Idempotency idempotency;

    public MoneyController(LedgerService ledger, Idempotency idempotency) {
        this.ledger = ledger;
        this.idempotency = idempotency;
    }

    @PostMapping("/deposits")
    ResponseEntity<String> deposit(@RequestHeader(value = KEY, required = false) String key,
                                   @Valid @RequestBody AccountAmountRequest r) {
        return idempotency.run(key, Idempotency.hash("deposit", r.accountId(), r.amountMinor(), r.currency()),
                () -> new Outcome(201, ledger.deposit(r.accountId(), r.amountMinor(), r.currency())));
    }

    @PostMapping("/withdrawals")
    ResponseEntity<String> withdraw(@RequestHeader(value = KEY, required = false) String key,
                                    @Valid @RequestBody AccountAmountRequest r) {
        return idempotency.run(key, Idempotency.hash("withdrawal", r.accountId(), r.amountMinor(), r.currency()),
                () -> new Outcome(201, ledger.withdraw(r.accountId(), r.amountMinor(), r.currency())));
    }

    @PostMapping("/transfers")
    ResponseEntity<String> transfer(@RequestHeader(value = KEY, required = false) String key,
                                    @Valid @RequestBody TwoAccountRequest r) {
        return idempotency.run(key,
                Idempotency.hash("transfer", r.fromAccountId(), r.toAccountId(), r.amountMinor(), r.currency()),
                () -> new Outcome(201, ledger.transfer(r.fromAccountId(), r.toAccountId(), r.amountMinor(), r.currency())));
    }

    @PostMapping("/transfers/{id}/reversal")
    ResponseEntity<String> reverse(@RequestHeader(value = KEY, required = false) String key, @PathVariable UUID id) {
        return idempotency.run(key, Idempotency.hash("reversal", id),
                () -> new Outcome(201, ledger.reverse(id)));
    }

    @PostMapping("/holds")
    ResponseEntity<String> placeHold(@RequestHeader(value = KEY, required = false) String key,
                                     @Valid @RequestBody TwoAccountRequest r) {
        return idempotency.run(key,
                Idempotency.hash("hold", r.fromAccountId(), r.toAccountId(), r.amountMinor(), r.currency()),
                () -> new Outcome(201, ledger.placeHold(r.fromAccountId(), r.toAccountId(), r.amountMinor(), r.currency())));
    }

    @PostMapping("/holds/{id}/capture")
    ResponseEntity<String> capture(@RequestHeader(value = KEY, required = false) String key, @PathVariable UUID id) {
        return idempotency.run(key, Idempotency.hash("capture", id), () -> new Outcome(201, ledger.capture(id)));
    }

    @PostMapping("/holds/{id}/release")
    ResponseEntity<String> release(@RequestHeader(value = KEY, required = false) String key, @PathVariable UUID id) {
        return idempotency.run(key, Idempotency.hash("release", id), () -> new Outcome(200, ledger.release(id)));
    }
}
