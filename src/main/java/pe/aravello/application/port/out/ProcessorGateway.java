package pe.aravello.application.port.out;

import pe.aravello.domain.model.CustomerRecord;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;

/** Calls API Procesor for one record. */
public interface ProcessorGateway {

    ProcessingResult process(MessageContext context, CustomerRecord record);
}
