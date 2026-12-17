package dev.ledger;

import dev.ledger.ReconciliationService.RunView;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Upload a bank file for a past UTC day, then read the stored result. No Idempotency-Key: nothing here moves money. */
@RestController
public class ReconciliationController {

    static final int MAX_FILE_BYTES = 5 * 1024 * 1024;

    private final ReconciliationService service;

    public ReconciliationController(ReconciliationService service) {
        this.service = service;
    }

    @PostMapping(value = "/reconciliations", consumes = "text/csv")
    @ResponseStatus(HttpStatus.CREATED)
    RunView upload(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
                   HttpServletRequest request) throws IOException {
        // Read one byte more than the limit, so an oversized body is noticed without ever holding all of it.
        byte[] file = request.getInputStream().readNBytes(MAX_FILE_BYTES + 1);
        if (file.length > MAX_FILE_BYTES) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "FILE_TOO_LARGE",
                    "The bank file may be at most " + MAX_FILE_BYTES + " bytes");
        }
        return service.reconcile(date, file);
    }

    @GetMapping("/reconciliations/{id}")
    RunView get(@PathVariable UUID id) {
        return service.get(id);
    }
}
