package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.ledger.Reconciler.BankRow;
import dev.ledger.Reconciler.LedgerRow;
import dev.ledger.Reconciler.Mismatch;
import dev.ledger.Reconciler.Result;
import dev.ledger.Reconciler.Type;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** No database and no Spring: just rows in, mismatches out. */
class ReconcilerTest {

    static final LocalDate DAY = LocalDate.of(2025, 3, 10);
    static final Instant NOON = Instant.parse("2025-03-10T12:00:00Z");
    static final String ID1 = "11111111-1111-1111-1111-111111111111";
    static final String ID2 = "22222222-2222-2222-2222-222222222222";

    static LedgerRow mine(String ref, String kind, long amount, String currency, Instant at) {
        return new LedgerRow(ref, kind, amount, currency, at);
    }

    static BankRow bank(String ref, String kind, long amount, String currency) {
        return new BankRow(ref, kind, amount, currency);
    }

    static Result compare(List<LedgerRow> ledger, List<BankRow> bank) {
        return Reconciler.compare(DAY, ledger, bank, Map.of());
    }

    @Test
    void identicalSidesMatchWithNoMismatches() {
        Result r = compare(
                List.of(mine(ID1, "DEPOSIT", 500, "CAD", NOON), mine(ID2, "WITHDRAWAL", 70, "USD", NOON)),
                List.of(bank(ID2, "WITHDRAWAL", 70, "USD"), bank(ID1, "DEPOSIT", 500, "CAD")));
        assertThat(r.mismatches()).isEmpty();
        assertThat(r.ledgerRows()).isEqualTo(2);
        assertThat(r.bankRows()).isEqualTo(2);
        assertThat(r.matched()).isEqualTo(2);
    }

    @Test
    void emptyDayAndEmptyFileIsFine() {
        Result r = compare(List.of(), List.of());
        assertThat(r).isEqualTo(new Result(0, 0, 0, List.of()));
    }

    @Test
    void uuidsCompareCaseInsensitively() {
        Result r = compare(List.of(mine(ID1.replace('1', 'a'), "DEPOSIT", 5, "CAD", NOON)),
                List.of(bank(ID1.replace('1', 'a').toUpperCase(), "DEPOSIT", 5, "CAD")));
        assertThat(r.mismatches()).isEmpty();
        assertThat(r.matched()).isEqualTo(1);
    }

    @Test
    void ledgerRowNotInTheBankFileIsMissingAtBank() {
        Result r = compare(List.of(mine(ID1, "DEPOSIT", 500, "CAD", NOON)), List.of());
        assertThat(r.mismatches()).singleElement().satisfies(m -> {
            assertThat(m.type()).isEqualTo(Type.MISSING_AT_BANK);
            assertThat(m.reference()).isEqualTo(ID1);
            assertThat(m.ledgerValue()).isEqualTo("DEPOSIT 500 CAD");
            assertThat(m.bankValue()).isNull();
            assertThat(m.likelyCause()).doesNotContain("tomorrow");
        });
        assertThat(r.matched()).isZero();
    }

    @Test
    void missingAtBankInTheLastFifteenMinutesProbablyLandsTomorrow() {
        Instant justInside = Instant.parse("2025-03-10T23:45:00Z");   // exactly 15 minutes before the day ends
        Instant justOutside = Instant.parse("2025-03-10T23:44:59Z");
        Result r = compare(List.of(mine(ID1, "DEPOSIT", 5, "CAD", justInside), mine(ID2, "DEPOSIT", 5, "CAD", justOutside)),
                List.of());
        assertThat(r.mismatches().get(0).likelyCause()).contains("tomorrow");
        assertThat(r.mismatches().get(1).likelyCause()).doesNotContain("tomorrow");
    }

    @Test
    void textReferencesAreMissingInLedgerNotErrors() {
        Result r = compare(List.of(), List.of(bank("not-a-uuid", "DEPOSIT", 9, "CAD"), bank(ID1, "DEPOSIT", 9, "CAD")));
        assertThat(r.mismatches()).extracting(Mismatch::type).containsExactly(Type.MISSING_IN_LEDGER, Type.MISSING_IN_LEDGER);
        assertThat(r.mismatches().get(0).reference()).isEqualTo("not-a-uuid");
        assertThat(r.mismatches().get(0).ledgerValue()).isNull();
        assertThat(r.mismatches().get(0).bankValue()).isEqualTo("DEPOSIT 9 CAD");
    }

    @Test
    void textReferencesAreCaseSensitive() {
        Result r = compare(List.of(), List.of(bank("abc", "DEPOSIT", 9, "CAD"), bank("ABC", "DEPOSIT", 9, "CAD")));
        assertThat(r.mismatches()).extracting(Mismatch::type).containsExactly(Type.MISSING_IN_LEDGER, Type.MISSING_IN_LEDGER);
    }

    @Test
    void aTransferFromAnotherDayIsMissingInLedgerWithThatDayInTheCause() {
        Result r = Reconciler.compare(DAY, List.of(), List.of(bank(ID1.toUpperCase(), "DEPOSIT", 9, "CAD")),
                Map.of(ID1, LocalDate.of(2025, 3, 9)));
        assertThat(r.mismatches()).singleElement().satisfies(m -> {
            assertThat(m.type()).isEqualTo(Type.MISSING_IN_LEDGER);
            assertThat(m.likelyCause()).contains("2025-03-09");
        });
    }

    @Test
    void oneItemPerDifferingField() {
        Result r = compare(List.of(mine(ID1, "DEPOSIT", 500, "CAD", NOON)), List.of(bank(ID1, "WITHDRAWAL", 400, "USD")));
        assertThat(r.mismatches()).extracting(Mismatch::type)
                .containsExactly(Type.KIND_MISMATCH, Type.AMOUNT_MISMATCH, Type.CURRENCY_MISMATCH);
        assertThat(r.mismatches().get(1).ledgerValue()).isEqualTo("500");
        assertThat(r.mismatches().get(1).bankValue()).isEqualTo("400");
        assertThat(r.mismatches().get(0).ledgerValue()).isEqualTo("DEPOSIT");
        assertThat(r.mismatches().get(0).bankValue()).isEqualTo("WITHDRAWAL");
        assertThat(r.matched()).isZero();
    }

    @Test
    void justOneFieldDiffering() {
        Result r = compare(List.of(mine(ID1, "DEPOSIT", 500, "CAD", NOON)), List.of(bank(ID1, "DEPOSIT", 501, "CAD")));
        assertThat(r.mismatches()).extracting(Mismatch::type).containsExactly(Type.AMOUNT_MISMATCH);
    }

    @Test
    void everyExtraBankRowIsOneDuplicateAndOnlyTheFirstRowIsCompared() {
        Result r = compare(List.of(mine(ID1, "DEPOSIT", 500, "CAD", NOON)),
                List.of(bank(ID1, "DEPOSIT", 500, "CAD"), bank(ID1.toUpperCase(), "DEPOSIT", 999, "USD"), bank(ID1, "DEPOSIT", 500, "CAD")));
        assertThat(r.mismatches()).extracting(Mismatch::type).containsExactly(Type.DUPLICATE_AT_BANK, Type.DUPLICATE_AT_BANK);
        assertThat(r.mismatches().get(0).ledgerValue()).isEqualTo("DEPOSIT 500 CAD");
        assertThat(r.mismatches().get(0).bankValue()).isEqualTo("DEPOSIT 999 USD");
        assertThat(r.matched()).as("a duplicated reference is not matched").isZero();
        assertThat(r.bankRows()).isEqualTo(3);
    }

    @Test
    void duplicateWithADifferingFirstRowReportsBoth() {
        Result r = compare(List.of(mine(ID1, "DEPOSIT", 500, "CAD", NOON)),
                List.of(bank(ID1, "DEPOSIT", 400, "CAD"), bank(ID1, "DEPOSIT", 500, "CAD")));
        assertThat(r.mismatches()).extracting(Mismatch::type).containsExactly(Type.AMOUNT_MISMATCH, Type.DUPLICATE_AT_BANK);
    }

    @Test
    void aReferenceMissingInLedgerAndRepeatedIsOneMissingPlusDuplicates() {
        Result r = compare(List.of(), List.of(bank("X", "DEPOSIT", 1, "CAD"), bank("X", "DEPOSIT", 1, "CAD")));
        assertThat(r.mismatches()).extracting(Mismatch::type).containsExactly(Type.MISSING_IN_LEDGER, Type.DUPLICATE_AT_BANK);
        assertThat(r.mismatches().get(1).ledgerValue()).isNull();
    }

    @Test
    void matchedCountsOnlyCleanReferences() {
        Result r = compare(
                List.of(mine(ID1, "DEPOSIT", 5, "CAD", NOON), mine(ID2, "DEPOSIT", 5, "CAD", NOON)),
                List.of(bank(ID1, "DEPOSIT", 5, "CAD"), bank(ID2, "DEPOSIT", 6, "CAD"), bank("zzz", "DEPOSIT", 1, "CAD")));
        assertThat(r.matched()).isEqualTo(1);
        assertThat(r.ledgerRows()).isEqualTo(2);
        assertThat(r.bankRows()).isEqualTo(3);
    }
}
