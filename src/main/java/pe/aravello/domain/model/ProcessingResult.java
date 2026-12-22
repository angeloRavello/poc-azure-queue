package pe.aravello.domain.model;

import java.util.Objects;

/**
 * Outcome of processing one inbound message, as returned by the processing service. It is the
 * payload forwarded to every outbound channel.
 *
 * @param processId id of the processed record
 * @param status    processing status reported by the service, for example {@code PROCESSED}
 * @param message   optional human-readable detail
 */
public record ProcessingResult(String processId, String status, String message) {

    public ProcessingResult {
        Objects.requireNonNull(processId, "processId is required");
        Objects.requireNonNull(status, "status is required");
    }
}
