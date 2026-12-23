package pe.aravello.infrastructure.parsing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pe.aravello.domain.exception.InvalidMessageException;
import pe.aravello.domain.model.CustomerRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PipeDelimitedRecordParserTest {

    private static final CustomerRecord EXPECTED = new CustomerRecord("CUST-1", "12345678", "4111111111111111");

    private final PipeDelimitedRecordParser parser = new PipeDelimitedRecordParser();

    @Test
    void mapsTheFirstThreeFields() {
        assertEquals(EXPECTED, parser.parse("CUST-1|12345678|4111111111111111"));
    }

    @Test
    void ignoresExtraFields() {
        assertEquals(EXPECTED, parser.parse("CUST-1|12345678|4111111111111111|2026-12-22|PEN|100.00"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CUST-1|12345678|4111111111111111\n", "CUST-1|12345678|4111111111111111\r\n",
            " CUST-1 | 12345678 | 4111111111111111 "})
    void toleratesATrailingLineBreakAndSpaces(String row) {
        assertEquals(EXPECTED, parser.parse(row));
    }

    @Test
    void tooFewFieldsIsInvalid() {
        InvalidMessageException e = assertThrows(InvalidMessageException.class, () -> parser.parse("CUST-1|12345678"));

        assertEquals("expected at least 3 fields separated by '|', found 2", e.getMessage());
    }

    @Test
    void emptyTrailingFieldIsReportedAsMissing() {
        InvalidMessageException e = assertThrows(InvalidMessageException.class, () -> parser.parse("CUST-1|12345678|"));

        assertEquals("cardNumber is required", e.getMessage());
    }

    @Test
    void aCarriageReturnInsideTheRowIsInvalid() {
        assertThrows(InvalidMessageException.class, () -> parser.parse("CUST-1|1234\r5678|4111111111111111"));
    }

    @Test
    void severalRowsInOneMessageAreInvalid() {
        assertThrows(InvalidMessageException.class, () -> parser.parse("A|1|2\nB|3|4"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\n"})
    void emptyMessageIsInvalid(String payload) {
        assertThrows(InvalidMessageException.class, () -> parser.parse(payload));
    }

    @Test
    void nullMessageIsInvalid() {
        assertThrows(InvalidMessageException.class, () -> parser.parse(null));
    }

    @Test
    void errorsNeverEchoTheFieldValues() {
        InvalidMessageException e = assertThrows(InvalidMessageException.class, () -> parser.parse("4111111111111111"));

        assertFalse(e.getMessage().contains("4111"));
        assertTrue(e.getMessage().contains("found 1"));
    }
}
