package pe.aravello.application.port.out;

import pe.aravello.domain.model.MessageContext;

/**
 * Sends a message that could not be processed to the failed-message queue (queue02), with its
 * original text unchanged, so another flow can handle it. Must return only once it is stored.
 */
public interface FailedMessagePublisher {

    void publish(MessageContext source);
}
