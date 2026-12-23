package pe.aravello.application.port.out;

import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessedRecordEvent;

/** Sends the processed-record event to Kafka. Must return only once the broker has it. */
public interface EventPublisher {

    void publish(MessageContext source, ProcessedRecordEvent event);
}
