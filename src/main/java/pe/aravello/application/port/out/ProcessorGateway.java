package pe.aravello.application.port.out;

import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;

public interface ProcessorGateway {

    /**
     * Sends the inbound message to the external processing service.
     *
     * @return the processing result reported by the service
     */
    ProcessingResult process(MessageContext context);
}
