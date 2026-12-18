package pe.aravello.domain.model;

import java.time.OffsetDateTime;
import java.util.Objects;

/**
 * Immutable, transport-agnostic view of an inbound message. It is passed explicitly through
 * every step of the processing flow, so it never depends on the executing thread.
 *
 * @param messageId     broker-assigned id of the inbound message
 * @param correlationId id used to correlate logs and downstream calls; stable across retries
 * @param attempt       delivery attempt number (1 = first delivery)
 * @param enqueuedAt    when the message was enqueued, if the broker provides it
 * @param payload       raw message body
 */
public record MessageContext(
        String messageId,
        String correlationId,
        long attempt,
        OffsetDateTime enqueuedAt,
        String payload) {

    public MessageContext {
        Objects.requireNonNull(messageId, "messageId is required");
        Objects.requireNonNull(correlationId, "correlationId is required");
        Objects.requireNonNull(payload, "payload is required");
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt must be >= 1");
        }
    }
}
