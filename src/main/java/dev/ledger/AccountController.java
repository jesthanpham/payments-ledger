package dev.ledger;

import dev.ledger.Dtos.AccountView;
import dev.ledger.Dtos.CreateAccountRequest;
import dev.ledger.Dtos.EntryView;
import dev.ledger.Dtos.TransferView;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Account creation and reads. These are not money movements, so no Idempotency-Key is needed. */
@RestController
public class AccountController {

    private final LedgerService ledger;

    public AccountController(LedgerService ledger) {
        this.ledger = ledger;
    }

    @PostMapping("/accounts")
    @ResponseStatus(HttpStatus.CREATED)
    AccountView create(@Valid @RequestBody CreateAccountRequest request) {
        return ledger.createAccount(request.name(), request.currency());
    }

    @GetMapping("/accounts/{id}")
    AccountView get(@PathVariable UUID id) {
        return ledger.getAccount(id);
    }

    @GetMapping("/accounts/{id}/entries")
    List<EntryView> entries(@PathVariable UUID id,
                            @RequestParam(defaultValue = "50") int limit,
                            @RequestParam(required = false) Long beforeId) {
        if (limit < 1 || limit > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "limit must be between 1 and 200");
        }
        return ledger.entries(id, limit, beforeId);
    }

    @GetMapping("/transfers/{id}")
    TransferView transfer(@PathVariable UUID id) {
        return ledger.getTransfer(id);
    }
}
