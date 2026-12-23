package pe.aravello.domain.model;

import java.time.OffsetDateTime;

/**
 * Event sent to Kafka once a record has been processed. Sensitive fields are already encrypted:
 * the event never carries them in clear text.
 *
 * @param processId               id returned by API Procesor
 * @param status                  API Procesor status ({@code PROCESSED} or {@code REJECTED})
 * @param message                 API Procesor message, if any
 * @param customerId              customer identifier, in clear text
 * @param encryptedDocumentNumber document number, encrypted
 * @param encryptedCardNumber     card number, encrypted
 * @param enqueuedAt              when the inbound message was enqueued, if known
 */
public record ProcessedRecordEvent(
        String processId,
        String status,
        String message,
        String customerId,
        String encryptedDocumentNumber,
        String encryptedCardNumber,
        OffsetDateTime enqueuedAt) {
}
