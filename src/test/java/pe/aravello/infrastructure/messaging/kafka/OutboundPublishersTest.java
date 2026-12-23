package pe.aravello.infrastructure.messaging.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import pe.aravello.domain.exception.MessageProcessingException;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessedRecordEvent;
import pe.aravello.infrastructure.messaging.OutboundPayloadSerializer;
import pe.aravello.infrastructure.messaging.azure.AzureQueueFailedMessagePublisher;
import pe.aravello.infrastructure.messaging.azure.queue02.Queue02Client;
import pe.aravello.infrastructure.messaging.mock.MockQueueFailedMessagePublisher;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboundPublishersTest {

    private static final String ROW = "CUST-1|12345678|4111111111111111";
    private static final MessageContext CONTEXT = new MessageContext("m-1", "c-1", 1, null, ROW);
    private static final ProcessedRecordEvent EVENT =
            new ProcessedRecordEvent("p-1", "PROCESSED", "hello world", "CUST-1", "v1:doc", "v1:card", null);

    private final OutboundPayloadSerializer serializer = new OutboundPayloadSerializer(new ObjectMapper());

    @Test
    void serializesTheEventAsJson() {
        assertEquals("{\"processId\":\"p-1\",\"status\":\"PROCESSED\",\"message\":\"hello world\",\"customerId\":\"CUST-1\","
                + "\"encryptedDocumentNumber\":\"v1:doc\",\"encryptedCardNumber\":\"v1:card\",\"enqueuedAt\":null}",
                serializer.toJson(EVENT));
    }

    @Test
    void serializationFailureIsAProcessingFailure() throws JsonProcessingException {
        ObjectMapper broken = mock(ObjectMapper.class);
        when(broken.writeValueAsString(any())).thenThrow(new JsonProcessingException("boom") { });

        assertThrows(MessageProcessingException.class, () -> new OutboundPayloadSerializer(broken).toJson(EVENT));
    }

    @Test
    void mockKafkaPublisherAcceptsTheEvent() {
        KafkaProducerProperties properties = mock(KafkaProducerProperties.class);
        when(properties.topic()).thenReturn("processed-records");

        assertDoesNotThrow(() -> new MockKafkaEventPublisher(properties, serializer).publish(CONTEXT, EVENT));
    }

    @Test
    void failedMessageGoesToQueue02WithItsOriginalText() {
        Queue02Client queue = mock(Queue02Client.class);
        when(queue.send(ROW)).thenReturn("q-1");

        new AzureQueueFailedMessagePublisher(queue).publish(CONTEXT);

        verify(queue).send(ROW);
    }

    @Test
    void queue02FailureIsAProcessingFailure() {
        Queue02Client queue = mock(Queue02Client.class);
        when(queue.send(any())).thenThrow(new RuntimeException("azure down"));
        when(queue.name()).thenReturn("queue02");

        assertThrows(MessageProcessingException.class, () -> new AzureQueueFailedMessagePublisher(queue).publish(CONTEXT));
    }

    @Test
    void mockFailedPublisherAcceptsTheMessage() {
        assertDoesNotThrow(() -> new MockQueueFailedMessagePublisher().publish(CONTEXT));
    }
}
