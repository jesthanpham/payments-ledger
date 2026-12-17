package dev.ledger;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Request and response shapes. Amounts are integer minor units (cents). */
public final class Dtos {

    private Dtos() {
    }

    public static final long MAX_AMOUNT_MINOR = 100_000_000_000L; // 1_000_000_000_00
    private static final String CURRENCIES = "CAD|USD";

    public record CreateAccountRequest(
            @NotBlank @Size(max = 100) @Pattern(regexp = "[^\\u0000]*", message = "must not contain a NUL character") String name,
            @NotNull @Pattern(regexp = CURRENCIES) String currency) {
    }

    /** Used by deposits and withdrawals. */
    public record AccountAmountRequest(
            @NotNull UUID accountId,
            @NotNull @Min(1) @Max(MAX_AMOUNT_MINOR) Long amountMinor,
            @NotNull @Pattern(regexp = CURRENCIES) String currency) {
    }

    /** Used by transfers and holds. */
    public record TwoAccountRequest(
            @NotNull UUID fromAccountId,
            @NotNull UUID toAccountId,
            @NotNull @Min(1) @Max(MAX_AMOUNT_MINOR) Long amountMinor,
            @NotNull @Pattern(regexp = CURRENCIES) String currency) {
    }

    public record AccountView(UUID id, String name, String currency, String type,
                              long balanceMinor, long heldMinor, long availableMinor, Instant createdAt) {
    }

    public record EntryView(long id, UUID transferId, UUID accountId, long amountMinor,
                            long balanceAfterMinor, Instant createdAt) {
    }

    public record TransferView(UUID id, String kind, UUID fromAccountId, UUID toAccountId, long amountMinor,
                               String currency, UUID reversesTransferId, UUID holdId, Instant createdAt) {
    }

    public record HoldView(UUID id, UUID fromAccountId, UUID toAccountId, long amountMinor, String currency,
                           String status, Instant createdAt, Instant updatedAt) {
    }

    public record IntegrityReport(boolean ok, List<Check> checks) {
    }

    public record Check(String name, long violations) {
    }
}
