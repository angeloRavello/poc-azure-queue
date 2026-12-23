package pe.aravello.infrastructure.messaging.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.MDC;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import pe.aravello.application.port.in.ProcessMessageUseCase;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;
import pe.aravello.infrastructure.logging.MessageLogContext;
import pe.aravello.infrastructure.messaging.OutboundPayloadSerializer;
import pe.aravello.infrastructure.messaging.mock.MockQueueResource.MockQueueError;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class MockQueueResourceTest {

    private static final String PAYLOAD = "{\"name\":\"world\"}";

    @Mock
    ProcessMessageUseCase useCase;

    private MockQueueMessagePublisher publisher;
    private MockQueueResource resource;

    @BeforeEach
    void setUp() {
        publisher = new MockQueueMessagePublisher(new OutboundPayloadSerializer(new ObjectMapper()));
        resource = new MockQueueResource(useCase, publisher);
    }

    /** Makes the mocked use case behave like the real one: it ends by publishing to queue02. */
    private void useCasePublishes() {
        doAnswer(invocation -> {
            MessageContext context = invocation.getArgument(0);
            publisher.publish(context, new ProcessingResult(context.messageId(), "PROCESSED", "hello world"));
            return null;
        }).when(useCase).process(any());
    }

    @Test
    void returnsWhatWouldBePublishedToQueue02() {
        useCasePublishes();

        Response response = resource.send(PAYLOAD, "m-1", "c-1", 3);

        assertEquals(200, response.getStatus());
        assertEquals("{\"processId\":\"m-1\",\"status\":\"PROCESSED\",\"message\":\"hello world\"}", response.getEntity());
        assertEquals("m-1", response.getHeaderString(MockQueueResource.MESSAGE_ID));
        assertEquals("c-1", response.getHeaderString(MockQueueResource.CORRELATION_ID));
        ArgumentCaptor<MessageContext> context = ArgumentCaptor.forClass(MessageContext.class);
        verify(useCase).process(context.capture());
        assertEquals("m-1", context.getValue().messageId());
        assertEquals("c-1", context.getValue().correlationId());
        assertEquals(3, context.getValue().attempt());
        assertEquals(PAYLOAD, context.getValue().payload());
        assertNotNull(context.getValue().enqueuedAt());
    }

    @Test
    void withoutHeadersGeneratesTheIdAndUsesItAsCorrelationId() {
        useCasePublishes();

        Response response = resource.send(PAYLOAD, null, " ", 1);

        String id = response.getHeaderString(MockQueueResource.MESSAGE_ID);
        assertNotNull(id);
        assertEquals(id, response.getHeaderString(MockQueueResource.CORRELATION_ID));
    }

    @Test
    void bindsTheMessageToTheLogContextWhileProcessing() {
        AtomicReference<Object> correlation = new AtomicReference<>();
        doAnswer(invocation -> {
            correlation.set(MDC.get(MessageLogContext.CORRELATION_ID));
            MessageContext context = invocation.getArgument(0);
            publisher.publish(context, new ProcessingResult(context.messageId(), "PROCESSED", null));
            return null;
        }).when(useCase).process(any());

        resource.send(PAYLOAD, "m-1", "c-1", 1);

        assertEquals("c-1", correlation.get());
        assertNull(MDC.get(MessageLogContext.CORRELATION_ID));
    }

    @Test
    void rejectsAnEmptyBody() {
        Response response = resource.send("  ", "m-1", null, 1);

        assertEquals(400, response.getStatus());
        verify(useCase, never()).process(any());
    }

    @Test
    void rejectsAnAttemptBelowOne() {
        Response response = resource.send(PAYLOAD, "m-1", null, 0);

        assertEquals(400, response.getStatus());
        verify(useCase, never()).process(any());
    }

    @Test
    void returnsTheFailureWithTheMessageId() {
        doThrow(new IllegalStateException("API Procesor down")).when(useCase).process(any());

        Response response = resource.send(PAYLOAD, "m-1", null, 1);

        assertEquals(500, response.getStatus());
        MockQueueError error = (MockQueueError) response.getEntity();
        assertEquals("m-1", error.messageId());
        assertTrue(error.error().contains("API Procesor down"));
    }

    @Test
    void failsWhenTheFlowPublishesNothing() {
        Response response = resource.send(PAYLOAD, "m-1", null, 1);

        assertEquals(500, response.getStatus());
    }

    @Test
    void forgetsThePayloadOnceReturned() {
        useCasePublishes();
        resource.send(PAYLOAD, "m-1", null, 1);

        assertTrue(publisher.take("m-1").isEmpty());
    }
}
