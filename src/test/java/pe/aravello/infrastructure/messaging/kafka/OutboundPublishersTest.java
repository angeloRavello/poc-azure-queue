package pe.aravello.infrastructure.messaging.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import pe.aravello.domain.exception.MessageProcessingException;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;
import pe.aravello.infrastructure.messaging.OutboundPayloadSerializer;
import pe.aravello.infrastructure.messaging.azure.AzureQueueMessagePublisher;
import pe.aravello.infrastructure.messaging.azure.queue02.Queue02Client;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboundPublishersTest {

    private static final MessageContext CONTEXT = new MessageContext("m-1", "c-1", 1, null, "{}");
    private static final ProcessingResult RESULT = new ProcessingResult("m-1", "PROCESSED", "hello world");
    private static final String JSON = "{\"processId\":\"m-1\",\"status\":\"PROCESSED\",\"message\":\"hello world\"}";

    private final OutboundPayloadSerializer serializer = new OutboundPayloadSerializer(new ObjectMapper());

    @Test
    void serializesTheResultAsJson() {
        assertEquals(JSON, serializer.toJson(RESULT));
    }

    @Test
    void serializationFailureIsAProcessingFailure() throws JsonProcessingException {
        ObjectMapper broken = mock(ObjectMapper.class);
        when(broken.writeValueAsString(any())).thenThrow(new JsonProcessingException("boom") { });

        assertThrows(MessageProcessingException.class, () -> new OutboundPayloadSerializer(broken).toJson(RESULT));
    }

    @Test
    void mockKafkaPublisherAcceptsTheEvent() {
        KafkaProducerProperties properties = mock(KafkaProducerProperties.class);
        when(properties.topic()).thenReturn("processed-records");

        assertDoesNotThrow(() -> new MockKafkaEventPublisher(properties, serializer).publish(CONTEXT, RESULT));
    }

    @Test
    void queuePublisherSendsTheSameJson() {
        Queue02Client queue = mock(Queue02Client.class);
        when(queue.send(JSON)).thenReturn("q-1");

        new AzureQueueMessagePublisher(queue, serializer).publish(CONTEXT, RESULT);

        verify(queue).send(JSON);
    }

    @Test
    void queueFailureIsAProcessingFailure() {
        Queue02Client queue = mock(Queue02Client.class);
        when(queue.send(any())).thenThrow(new RuntimeException("azure down"));
        when(queue.name()).thenReturn("queue02");

        assertThrows(MessageProcessingException.class,
                () -> new AzureQueueMessagePublisher(queue, serializer).publish(CONTEXT, RESULT));
    }
}
