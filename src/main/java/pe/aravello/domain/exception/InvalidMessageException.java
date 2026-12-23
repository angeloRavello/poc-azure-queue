package pe.aravello.domain.exception;

/**
 * The inbound message can never be processed as it is (for example, it cannot be parsed).
 * Retrying it is pointless, so it is diverted to the failed-message queue right away.
 * Messages must never include field values: they may hold sensitive data.
 */
public class InvalidMessageException extends RuntimeException {

    public InvalidMessageException(String message) {
        super(message);
    }
}
