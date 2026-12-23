package pe.aravello.infrastructure.messaging.kafka;

import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import lombok.extern.jbosslog.JBossLog;
import pe.aravello.application.port.out.EventPublisher;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessedRecordEvent;
import pe.aravello.infrastructure.messaging.OutboundPayloadSerializer;

/**
 * Stand-in for a Kafka producer: builds the record a real producer would send and logs it.
 *
 * <p>The real adapter replaces this class behind the same port, with {@code quarkus-messaging-kafka}
 * ({@code @Channel Emitter<String>}) or the plain Kafka client. It must wait for the broker
 * acknowledgement before returning, for example
 * {@code emitter.send(message).toCompletableFuture().get(timeout, unit)}: the inbound message
 * is deleted after this method returns, so a fire-and-forget send could lose the event.
 * The key is the correlation id, which keeps every event of one record on the same partition.
 */
@JBossLog
@ApplicationScoped
@RequiredArgsConstructor
public class MockKafkaEventPublisher implements EventPublisher {

    private final KafkaProducerProperties properties;
    private final OutboundPayloadSerializer serializer;

    @Override
    public void publish(MessageContext source, ProcessedRecordEvent event) {
        String key = source.correlationId();
        String value = serializer.toJson(event);
        log.infof("[mock] Kafka record sent to topic %s, key %s: %s", properties.topic(), key, value);
    }
}
