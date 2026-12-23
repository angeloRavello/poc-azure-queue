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

    private final FieldEncryptor encryptor;

    public ProcessedRecordEvent create(MessageContext context, CustomerRecord record, ProcessingResult result) {
        return new ProcessedRecordEvent(
                result.processId(),
                result.status(),
                result.message(),
                record.customerId(),
                encryptor.encrypt(record.documentNumber()),
                encryptor.encrypt(record.cardNumber()),
                context.enqueuedAt());
    }
}
