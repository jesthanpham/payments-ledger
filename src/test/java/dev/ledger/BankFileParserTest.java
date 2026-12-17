package dev.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.ledger.Reconciler.BankRow;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class BankFileParserTest {

    static final String H = "reference,kind,amount_minor,currency\n";

    static List<BankRow> parse(String text) {
        return BankFileParser.parse(text.getBytes(StandardCharsets.UTF_8));
    }

    static void assertBad(String text, String message) {
        assertThatThrownBy(() -> parse(text)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.code()).isEqualTo("BAD_BANK_FILE");
            assertThat(e.status().value()).isEqualTo(400);
            assertThat(e.getMessage()).contains(message);
        });
    }

    @Test
    void readsRowsWithOrWithoutATrailingNewline() {
        assertThat(parse(H + "a,DEPOSIT,500,CAD\nb,WITHDRAWAL,7,USD\n")).containsExactly(
                new BankRow("a", "DEPOSIT", 500, "CAD"), new BankRow("b", "WITHDRAWAL", 7, "USD"));
        assertThat(parse(H + "a,DEPOSIT,500,CAD")).hasSize(1);
    }

    @Test
    void toleratesCrlfAndABom() {
        assertThat(parse("reference,kind,amount_minor,currency\r\na,DEPOSIT,500,CAD\r\n")).hasSize(1);
        assertThat(parse("﻿" + H + "a,DEPOSIT,500,CAD\n")).hasSize(1);
    }

    @Test
    void aHeaderOnlyFileHasNoRows() {
        assertThat(parse(H)).isEmpty();
        assertThat(parse("reference,kind,amount_minor,currency")).isEmpty();
    }

    @Test
    void referencesAreJustText() {
        assertThat(parse(H + "not a uuid,DEPOSIT,5,CAD\nÜber-ref,DEPOSIT,5,CAD\n")).hasSize(2);
    }

    @Test
    void theHeaderIsRequiredAndMustBeExact() {
        assertBad("", "line 1");
        assertBad("a,DEPOSIT,500,CAD\n", "line 1");
        assertBad("reference,kind,amount,currency\n", "line 1");
        assertBad("\n" + H, "line 1");
    }

    @Test
    void emptyReferenceIsMalformed() {
        assertBad(H + "a,DEPOSIT,5,CAD\n,DEPOSIT,5,CAD\n", "line 3: reference is empty");
        assertBad(H + "   ,DEPOSIT,5,CAD\n", "line 2: reference is empty");
    }

    @Test
    void wrongColumnCountIsMalformedWithItsLineNumber() {
        assertBad(H + "a,DEPOSIT,5\n", "line 2: expected 4 columns but found 3");
        assertBad(H + "a,DEPOSIT,5,CAD,extra\n", "line 2: expected 4 columns but found 5");
    }

    @Test
    void emptyKindOrCurrencyIsMalformed() {
        assertBad(H + "a,,5,CAD\n", "line 2: kind is empty");
        assertBad(H + "a,DEPOSIT,5,\n", "line 2: currency is empty");
    }

    @Test
    void amountMustBeAPositiveWholeNumber() {
        for (String bad : new String[] {"0", "-5", "5.00", "1e3", "abc", "", " 5", "+5", "99999999999999999999"}) {
            assertBad(H + "a,DEPOSIT," + bad + ",CAD\n", "line 2");
        }
    }

    @Test
    void blankLinesInTheMiddleAreMalformedButOneTrailingNewlineIsNot() {
        assertBad(H + "a,DEPOSIT,5,CAD\n\nb,DEPOSIT,5,CAD\n", "line 3: empty line");
        assertBad(H + "a,DEPOSIT,5,CAD\n\n", "line 3: empty line");
    }

    @Test
    void controlCharactersAndQuotesAreRejected() {
        assertBad(H + "a\u0000b,DEPOSIT,5,CAD\n", "line 2");
        assertBad(H + "a\tb,DEPOSIT,5,CAD\n", "line 2");
        assertBad(H + "\"a\",DEPOSIT,5,CAD\n", "line 2");
        assertBad(H + "a\rb,DEPOSIT,5,CAD\n", "line 2");
    }

    @Test
    void invalidUtf8IsRejectedWithTheLineItIsOn() {
        byte[] bytes = (H + "a,DEPOSIT,5,CAD\nb").getBytes(StandardCharsets.UTF_8);
        byte[] bad = java.util.Arrays.copyOf(bytes, bytes.length + 2);
        bad[bytes.length] = (byte) 0xC3; // a lead byte with nothing valid after it
        bad[bytes.length + 1] = ',';
        assertThatThrownBy(() -> BankFileParser.parse(bad)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.getMessage()).contains("line 3").contains("UTF-8"));
    }
}
