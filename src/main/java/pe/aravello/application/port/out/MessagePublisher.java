package pe.aravello.application.port.out;

import pe.aravello.domain.model.MessageContext;

public interface MessagePublisher {

    /**
     * Publishes a new outbound message derived from the given inbound context.
     */
    void publish(MessageContext source, String payload);
}
