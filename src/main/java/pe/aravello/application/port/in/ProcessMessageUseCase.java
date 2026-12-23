package pe.aravello.application.port.in;

import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingOutcome;

public interface ProcessMessageUseCase {

    /**
     * Processes one inbound message. Returning normally (processed or diverted) means the message
     * can be acknowledged; throwing means it must be redelivered and tried again.
     */
    ProcessingOutcome process(MessageContext context);
}
