package pe.aravello.infrastructure.messaging.mock;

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
import pe.aravello.domain.model.ProcessedRecordEvent;
import pe.aravello.domain.model.ProcessingOutcome;
import pe.aravello.infrastructure.logging.MessageLogContext;
import pe.aravello.infrastructure.messaging.mock.MockQueueResource.MockQueueError;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MockQueueResourceTest {

    private static final String ROW = "CUST-1|12345678|4111111111111111";
    private static final ProcessingOutcome PROCESSED = ProcessingOutcome.processed(
            new ProcessedRecordEvent("m-1", "PROCESSED", "hello world", "CUST-1", "v1:doc", "v1:card", null));

    @Mock
    ProcessMessageUseCase useCase;

    private MockQueueResource resource;

    @BeforeEach
    void setUp() {
        resource = new MockQueueResource(useCase);
    }

    @Test
    void returnsTheOutcomeOfTheFlow() {
        when(useCase.process(any())).thenReturn(PROCESSED);

        Response response = resource.send(ROW, "m-1", "c-1", 3);

        assertEquals(200, response.getStatus());
        assertSame(PROCESSED, response.getEntity());
        assertEquals("m-1", response.getHeaderString(MockQueueResource.MESSAGE_ID));
        assertEquals("c-1", response.getHeaderString(MockQueueResource.CORRELATION_ID));
        ArgumentCaptor<MessageContext> context = ArgumentCaptor.forClass(MessageContext.class);
        verify(useCase).process(context.capture());
        assertEquals("m-1", context.getValue().messageId());
        assertEquals("c-1", context.getValue().correlationId());
        assertEquals(3, context.getValue().attempt());
        assertEquals(ROW, context.getValue().payload());
        assertNotNull(context.getValue().enqueuedAt());
    }

    @Test
    void aDivertedMessageIsAnOutcomeToo() {
        ProcessingOutcome diverted = ProcessingOutcome.diverted("invalid message: expected at least 3 fields");
        when(useCase.process(any())).thenReturn(diverted);

        Response response = resource.send("bad row", "m-1", null, 1);

        assertEquals(200, response.getStatus());
        assertSame(diverted, response.getEntity());
    }

    @Test
    void withoutHeadersGeneratesTheIdAndUsesItAsCorrelationId() {
        when(useCase.process(any())).thenReturn(PROCESSED);

        Response response = resource.send(ROW, null, " ", 1);

        String id = response.getHeaderString(MockQueueResource.MESSAGE_ID);
        assertNotNull(id);
        assertEquals(id, response.getHeaderString(MockQueueResource.CORRELATION_ID));
    }

    @Test
    void bindsTheMessageToTheLogContextWhileProcessing() {
        AtomicReference<Object> correlation = new AtomicReference<>();
        when(useCase.process(any())).thenAnswer(invocation -> {
            correlation.set(MDC.get(MessageLogContext.CORRELATION_ID));
            return PROCESSED;
        });

        resource.send(ROW, "m-1", "c-1", 1);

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
        Response response = resource.send(ROW, "m-1", null, 0);

        assertEquals(400, response.getStatus());
        verify(useCase, never()).process(any());
    }

    @Test
    void aFailureTheQueueWouldRedeliverIsReturnedWithTheMessageId() {
        when(useCase.process(any())).thenThrow(new IllegalStateException("API Procesor down"));

        Response response = resource.send(ROW, "m-1", null, 1);

        assertEquals(500, response.getStatus());
        MockQueueError error = (MockQueueError) response.getEntity();
        assertEquals("m-1", error.messageId());
        assertFalse(error.error().contains("API Procesor down"), "exception details stay in the log");
    }
}
