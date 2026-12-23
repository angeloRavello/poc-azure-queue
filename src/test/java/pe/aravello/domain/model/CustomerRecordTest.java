package pe.aravello.domain.model;

import org.junit.jupiter.api.Test;
import pe.aravello.domain.exception.InvalidMessageException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CustomerRecordTest {

    @Test
    void toStringMasksTheSensitiveFields() {
        String text = new CustomerRecord("CUST-1", "12345678", "4111111111111111").toString();

        assertEquals("CustomerRecord[customerId=CUST-1, documentNumber=******78, cardNumber=************1111]", text);
        assertFalse(text.contains("4111111111111111"));
    }

    @Test
    void shortValuesAreFullyMasked() {
        assertEquals("***", CustomerRecord.mask("123"));
    }

    @Test
    void blankFieldsMakeTheMessageInvalid() {
        InvalidMessageException e = assertThrows(InvalidMessageException.class,
                () -> new CustomerRecord("CUST-1", " ", "4111111111111111"));

        assertEquals("documentNumber is required", e.getMessage());
    }
}
