package pe.aravello.domain.model;

import java.util.Objects;

/**
 * How a message ended. Either way the inbound message can be removed from its queue.
 *
 * @param status what happened
 * @param event  the event sent to Kafka, when {@code PROCESSED}
 * @param reason why the message was diverted, when {@code DIVERTED}
 */
public record ProcessingOutcome(Status status, ProcessedRecordEvent event, String reason) {

    public enum Status {
        /** The flow finished and the event was sent to Kafka. */
        PROCESSED,
        /** The flow could not finish; the original message was sent to the failed-message queue. */
        DIVERTED
    }

    public ProcessingOutcome {
        Objects.requireNonNull(status, "status is required");
    }

    public static ProcessingOutcome processed(ProcessedRecordEvent event) {
        return new ProcessingOutcome(Status.PROCESSED, Objects.requireNonNull(event, "event is required"), null);
    }

    public static ProcessingOutcome diverted(String reason) {
        return new ProcessingOutcome(Status.DIVERTED, null, reason);
    }
}
