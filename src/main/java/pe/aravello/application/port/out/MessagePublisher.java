package pe.aravello.application.port.out;

import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;

public interface MessagePublisher {

    /**
     * Publishes a new outbound message carrying the processing result of the given inbound message.
     */
    void publish(MessageContext source, ProcessingResult result);
}
