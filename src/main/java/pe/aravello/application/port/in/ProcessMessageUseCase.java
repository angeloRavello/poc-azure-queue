package pe.aravello.application.port.in;

import pe.aravello.domain.model.MessageContext;

public interface ProcessMessageUseCase {

    /**
     * Processes one inbound message. Returning normally means the message can be acknowledged;
     * throwing means it must be retried.
     */
    void process(MessageContext context);
}
