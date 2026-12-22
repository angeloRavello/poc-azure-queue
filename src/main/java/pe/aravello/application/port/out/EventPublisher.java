package pe.aravello.application.port.out;

import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;

public interface EventPublisher {

    /**
     * Publishes the processing result as an event. Returning normally means the event was
     * accepted by the broker; throwing means the inbound message must be retried.
     */
    void publish(MessageContext source, ProcessingResult result);
}
