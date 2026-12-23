package pe.aravello.application.service;

import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import pe.aravello.application.port.out.FieldEncryptor;
import pe.aravello.domain.model.CustomerRecord;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessedRecordEvent;
import pe.aravello.domain.model.ProcessingResult;

/**
 * Builds the Kafka event. Deciding which fields are sensitive is a business rule, so it lives
 * here; how they are encrypted is the {@link FieldEncryptor} adapter's concern.
 */
@ApplicationScoped
@RequiredArgsConstructor
public class ProcessedRecordEventFactory {

    /** Field names bound to each ciphertext; consumers pass the same ones to decrypt. */
    public static final String DOCUMENT_NUMBER = "documentNumber";
    public static final String CARD_NUMBER = "cardNumber";

    private final FieldEncryptor encryptor;

    public ProcessedRecordEvent create(MessageContext context, CustomerRecord record, ProcessingResult result) {
        return new ProcessedRecordEvent(
                result.processId(),
                result.status(),
                result.message(),
                record.customerId(),
                encryptor.encrypt(DOCUMENT_NUMBER, record.documentNumber()),
                encryptor.encrypt(CARD_NUMBER, record.cardNumber()),
                context.enqueuedAt());
    }
}
