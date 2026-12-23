package pe.aravello.application.service;

import org.junit.jupiter.api.Test;
import pe.aravello.application.port.out.FieldEncryptor;
import pe.aravello.domain.model.CustomerRecord;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessedRecordEvent;
import pe.aravello.domain.model.ProcessingResult;

import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProcessedRecordEventFactoryTest {

    @Test
    void encryptsTheSensitiveFieldsAndKeepsTheRest() {
        FieldEncryptor fake = (field, plaintext) -> "enc(" + field + ":" + plaintext + ")";
        OffsetDateTime enqueuedAt = OffsetDateTime.parse("2026-12-22T10:00:00Z");
        MessageContext context = new MessageContext("m-1", "c-1", 1, enqueuedAt, "row");
        CustomerRecord record = new CustomerRecord("CUST-1", "12345678", "4111111111111111");
        ProcessingResult result = new ProcessingResult("p-1", "PROCESSED", "hello world");

        ProcessedRecordEvent event = new ProcessedRecordEventFactory(fake).create(context, record, result);

        assertEquals(new ProcessedRecordEvent("p-1", "PROCESSED", "hello world", "CUST-1",
                "enc(documentNumber:12345678)", "enc(cardNumber:4111111111111111)", enqueuedAt), event);
    }
}
