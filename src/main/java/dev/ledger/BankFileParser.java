package dev.ledger;

import dev.ledger.Reconciler.BankRow;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;

/**
 * Reads the bank's CSV: UTF-8, a header line, then four plain columns per line (no quotes, no commas inside values).
 * CRLF and one trailing newline are fine. Anything else wrong rejects the whole file with its line number.
 */
public final class BankFileParser {

    static final String HEADER = "reference,kind,amount_minor,currency";

    private BankFileParser() {
    }

    public static List<BankRow> parse(byte[] file) {
        String text = decode(file);
        if (text.startsWith("\uFEFF")) { // a byte order mark, which Excel likes to add
            text = text.substring(1);
        }
        String[] lines = text.split("\n", -1);
        int count = lines.length;
        if (lines[count - 1].isEmpty()) { // the newline that ends the last line
            count--;
        }
        if (count == 0 || !stripCr(lines[0]).equals(HEADER)) {
            throw bad(1, "the first line must be the header " + HEADER);
        }
        List<BankRow> rows = new ArrayList<>();
        for (int i = 1; i < count; i++) {
            rows.add(parseLine(i + 1, stripCr(lines[i])));
        }
        return rows;
    }

    private static BankRow parseLine(int lineNumber, String line) {
        if (line.isEmpty()) {
            throw bad(lineNumber, "empty line");
        }
        for (char c : line.toCharArray()) {
            // Control characters (a NUL would also be refused by Postgres) and quotes are not plain CSV.
            if (c < 0x20 || c == 0x7f || c == '"') {
                throw bad(lineNumber, "contains a control character or a quote, which this format does not allow");
            }
        }
        String[] cols = line.split(",", -1);
        if (cols.length != 4) {
            throw bad(lineNumber, "expected 4 columns but found " + cols.length);
        }
        if (cols[0].isBlank()) {
            throw bad(lineNumber, "reference is empty");
        }
        if (cols[1].isBlank()) {
            throw bad(lineNumber, "kind is empty");
        }
        if (cols[3].isBlank()) {
            throw bad(lineNumber, "currency is empty");
        }
        return new BankRow(cols[0], cols[1], amount(lineNumber, cols[2]), cols[3]);
    }

    private static long amount(int lineNumber, String value) {
        if (!value.matches("[0-9]{1,18}")) { // digits only; 18 digits always fit in a long
            throw bad(lineNumber, "amount_minor must be a whole number of cents, got '" + value + "'");
        }
        long amount = Long.parseLong(value);
        if (amount <= 0) {
            throw bad(lineNumber, "amount_minor must be positive");
        }
        return amount;
    }

    private static String stripCr(String line) {
        return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
    }

    /** Strict UTF-8: bytes that are not valid UTF-8 reject the file instead of turning into garbage characters. */
    private static String decode(byte[] file) {
        ByteBuffer in = ByteBuffer.wrap(file);
        CharBuffer out = CharBuffer.allocate(file.length);
        CoderResult result = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(in, out, true);
        if (result.isError()) {
            int line = 1;
            for (int i = 0; i < in.position(); i++) {
                if (file[i] == '\n') {
                    line++;
                }
            }
            throw bad(line, "the file is not valid UTF-8");
        }
        out.flip();
        return out.toString();
    }

    private static ApiException bad(int lineNumber, String problem) {
        return new ApiException(HttpStatus.BAD_REQUEST, "BAD_BANK_FILE", "line " + lineNumber + ": " + problem);
    }
}
