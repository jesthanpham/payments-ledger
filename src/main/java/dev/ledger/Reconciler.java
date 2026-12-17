package dev.ledger;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Compares one UTC day of our ledger with the bank's file. Pure logic: no database, no Spring, so it is
 * tested with plain unit tests.
 *
 * Rules for one reference (the first bank row is the one compared, so a repeated reference is reported once
 * as DUPLICATE_AT_BANK per extra row and never as extra field differences):
 * - on both sides: one item per differing field (kind, amount, currency)
 * - ledger only: MISSING_AT_BANK
 * - bank only: MISSING_IN_LEDGER
 * - every bank row after the first with the same reference: DUPLICATE_AT_BANK
 */
public final class Reconciler {

    public enum Type {
        MISSING_AT_BANK, MISSING_IN_LEDGER, AMOUNT_MISMATCH, CURRENCY_MISMATCH, KIND_MISMATCH, DUPLICATE_AT_BANK
    }

    public record LedgerRow(String reference, String kind, long amountMinor, String currency, Instant createdAt) {
        String describe() {
            return kind + " " + amountMinor + " " + currency;
        }
    }

    public record BankRow(String reference, String kind, long amountMinor, String currency) {
        String describe() {
            return kind + " " + amountMinor + " " + currency;
        }
    }

    public record Mismatch(Type type, String reference, String ledgerValue, String bankValue, String likelyCause) {
    }

    public record Result(int ledgerRows, int bankRows, int matched, List<Mismatch> mismatches) {
    }

    /** A transfer this close to the end of the day may simply be booked by the bank on the next day. */
    static final Duration END_OF_DAY_GRACE = Duration.ofMinutes(15);

    private static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private Reconciler() {
    }

    /** References that look like UUIDs compare case-insensitively; anything else must match exactly. */
    public static String key(String reference) {
        return isUuid(reference) ? reference.toLowerCase() : reference;
    }

    public static boolean isUuid(String reference) {
        return UUID_TEXT.matcher(reference).matches();
    }

    /**
     * @param ledger        our DEPOSIT and WITHDRAWAL transfers for the day (references are unique)
     * @param bank          every data line of the bank file, in file order
     * @param otherDayTransfers  for bank references that are our deposits or withdrawals from a different day: key(reference) to that day
     */
    public static Result compare(LocalDate date, List<LedgerRow> ledger, List<BankRow> bank,
                                 Map<String, LocalDate> otherDayTransfers) {
        Instant dayEnd = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();

        Map<String, List<BankRow>> bankByReference = new LinkedHashMap<>();
        for (BankRow row : bank) {
            bankByReference.computeIfAbsent(key(row.reference()), k -> new ArrayList<>()).add(row);
        }

        List<Mismatch> out = new ArrayList<>();
        int matched = 0;

        for (LedgerRow mine : ledger) {
            List<BankRow> theirs = bankByReference.remove(key(mine.reference()));
            if (theirs == null) {
                boolean nearEnd = !mine.createdAt().isBefore(dayEnd.minus(END_OF_DAY_GRACE));
                out.add(new Mismatch(Type.MISSING_AT_BANK, mine.reference(), mine.describe(), null, nearEnd
                        ? "Created within 15 minutes of the end of the day, so it probably lands in tomorrow's bank file."
                        : "We recorded this transfer but the bank file does not list it. The bank may not have processed it."));
                continue;
            }
            BankRow first = theirs.get(0);
            int before = out.size();
            if (!mine.kind().equals(first.kind())) {
                out.add(new Mismatch(Type.KIND_MISMATCH, mine.reference(), mine.kind(), first.kind(),
                        "The bank booked this as a different kind of payment than we did."));
            }
            if (mine.amountMinor() != first.amountMinor()) {
                out.add(new Mismatch(Type.AMOUNT_MISMATCH, mine.reference(), String.valueOf(mine.amountMinor()),
                        String.valueOf(first.amountMinor()),
                        "The bank and the ledger disagree on the amount, for example a typo or a partial payment."));
            }
            if (!mine.currency().equals(first.currency())) {
                out.add(new Mismatch(Type.CURRENCY_MISMATCH, mine.reference(), mine.currency(), first.currency(),
                        "The bank booked this in a different currency than we did."));
            }
            for (BankRow extra : theirs.subList(1, theirs.size())) {
                out.add(duplicate(mine.reference(), mine.describe(), extra));
            }
            if (theirs.size() == 1 && out.size() == before) {
                matched++;
            }
        }

        // Whatever is left in the map is a reference the ledger has no transfer for on this day.
        for (Map.Entry<String, List<BankRow>> left : bankByReference.entrySet()) {
            List<BankRow> rows = left.getValue();
            BankRow first = rows.get(0);
            LocalDate otherDay = otherDayTransfers.get(left.getKey());
            String cause = otherDay != null
                    ? "This is our transfer, but from " + otherDay + " (UTC), not from this date. The bank booked it on a different day than we did."
                    : "The bank lists a reference we have no deposit or withdrawal for. It may be a typo, another system's payment, or one we never recorded.";
            out.add(new Mismatch(Type.MISSING_IN_LEDGER, first.reference(), null, first.describe(), cause));
            for (BankRow extra : rows.subList(1, rows.size())) {
                out.add(duplicate(first.reference(), null, extra));
            }
        }

        return new Result(ledger.size(), bank.size(), matched, out);
    }

    private static Mismatch duplicate(String reference, String ledgerValue, BankRow extra) {
        return new Mismatch(Type.DUPLICATE_AT_BANK, reference, ledgerValue, extra.describe(),
                "The bank lists this reference more than once. It may have processed the payment twice.");
    }
}
