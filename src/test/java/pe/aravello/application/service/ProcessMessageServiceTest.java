package pe.aravello.application.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import pe.aravello.application.port.out.EventPublisher;
import pe.aravello.application.port.out.FailedMessagePublisher;
import pe.aravello.application.port.out.ProcessorGateway;
import pe.aravello.application.port.out.RecordParser;
import pe.aravello.domain.exception.InvalidMessageException;
import pe.aravello.domain.model.CustomerRecord;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessedRecordEvent;
import pe.aravello.domain.model.ProcessingOutcome;
import pe.aravello.domain.model.ProcessingResult;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ProcessMessageServiceTest {

    private static final int MAX_ATTEMPTS = 3;
    private static final String ROW = "CUST-1|12345678|4111111111111111";
    private static final CustomerRecord RECORD = new CustomerRecord("CUST-1", "12345678", "4111111111111111");
    private static final ProcessingResult RESULT = new ProcessingResult("m-1", "PROCESSED", "hello world");
    private static final ProcessedRecordEvent EVENT =
            new ProcessedRecordEvent("m-1", "PROCESSED", "hello world", "CUST-1", "v1:doc", "v1:card", null);

    @Mock
    RecordParser recordParser;
    @Mock
    ProcessorGateway processorGateway;
    @Mock
    ProcessedRecordEventFactory eventFactory;
    @Mock
    EventPublisher eventPublisher;
    @Mock
    FailedMessagePublisher failedMessagePublisher;

    private ProcessMessageService service;

    @BeforeEach
    void setUp() {
        service = new ProcessMessageService(recordParser, processorGateway, eventFactory, eventPublisher,
                failedMessagePublisher, new RetryPolicy(MAX_ATTEMPTS));
    }

    private static MessageContext attempt(long attempt) {
        return new MessageContext("m-1", "c-1", attempt, null, ROW);
    }

    private void flowSucceeds(MessageContext context) {
        when(recordParser.parse(ROW)).thenReturn(RECORD);
        when(processorGateway.process(context, RECORD)).thenReturn(RESULT);
        when(eventFactory.create(context, RECORD, RESULT)).thenReturn(EVENT);
    }

    @Test
    void parsesCallsTheApiBuildsTheEventAndSendsItToKafka() {
        MessageContext context = attempt(1);
        flowSucceeds(context);

        ProcessingOutcome outcome = service.process(context);

        assertEquals(ProcessingOutcome.processed(EVENT), outcome);
        InOrder order = inOrder(recordParser, processorGateway, eventFactory, eventPublisher);
        order.verify(recordParser).parse(ROW);
        order.verify(processorGateway).process(context, RECORD);
        order.verify(eventFactory).create(context, RECORD, RESULT);
        order.verify(eventPublisher).publish(context, EVENT);
        verifyNoInteractions(failedMessagePublisher);
    }

    @Test
    void rejectedIsABusinessOutcomeAndGoesToKafka() {
        MessageContext context = attempt(1);
        ProcessingResult rejected = new ProcessingResult("m-1", "REJECTED", "insufficient funds");
        when(recordParser.parse(ROW)).thenReturn(RECORD);
        when(processorGateway.process(context, RECORD)).thenReturn(rejected);
        when(eventFactory.create(context, RECORD, rejected)).thenReturn(EVENT);

        assertEquals(ProcessingOutcome.Status.PROCESSED, service.process(context).status());
        verify(eventPublisher).publish(context, EVENT);
        verifyNoInteractions(failedMessagePublisher);
    }

    @Test
    void invalidMessageIsDivertedAtOnceWithoutRetries() {
        MessageContext context = attempt(1);
        when(recordParser.parse(ROW)).thenThrow(new InvalidMessageException("expected at least 3 fields"));

        ProcessingOutcome outcome = service.process(context);

        assertEquals(ProcessingOutcome.Status.DIVERTED, outcome.status());
        assertTrue(outcome.reason().contains("expected at least 3 fields"));
        verify(failedMessagePublisher).publish(context);
        verifyNoInteractions(processorGateway, eventPublisher);
    }

    @Test
    void transientFailureBeforeTheLastAttemptIsRetried() {
        MessageContext context = attempt(MAX_ATTEMPTS - 1);
        RuntimeException down = new IllegalStateException("API Procesor down");
        when(recordParser.parse(ROW)).thenReturn(RECORD);
        when(processorGateway.process(context, RECORD)).thenThrow(down);

        assertSame(down, assertThrows(IllegalStateException.class, () -> service.process(context)));
        verifyNoInteractions(failedMessagePublisher, eventPublisher);
    }

    @Test
    void failureOnTheLastAttemptIsDiverted() {
        MessageContext context = attempt(MAX_ATTEMPTS);
        flowSucceeds(context);
        doThrow(new IllegalStateException("kafka down")).when(eventPublisher).publish(context, EVENT);

        ProcessingOutcome outcome = service.process(context);

        assertEquals(ProcessingOutcome.Status.DIVERTED, outcome.status());
        assertTrue(outcome.reason().contains("kafka down"));
        verify(failedMessagePublisher).publish(context);
    }

    @Test
    void messageAboveTheLimitIsDivertedWithoutProcessing() {
        MessageContext context = attempt(MAX_ATTEMPTS + 1);

        ProcessingOutcome outcome = service.process(context);

        assertEquals(ProcessingOutcome.Status.DIVERTED, outcome.status());
        verify(failedMessagePublisher).publish(context);
        verifyNoInteractions(recordParser, processorGateway, eventPublisher);
    }

    @Test
    void failedQueueOutageIsThrownSoTheMessageIsRedelivered() {
        MessageContext context = attempt(1);
        when(recordParser.parse(ROW)).thenThrow(new InvalidMessageException("message is empty"));
        doThrow(new IllegalStateException("queue02 down")).when(failedMessagePublisher).publish(any());

        assertThrows(IllegalStateException.class, () -> service.process(context));
    }

    @Test
    void encryptionFailureIsRetriedLikeAnyTransientFailure() {
        MessageContext context = attempt(1);
        when(recordParser.parse(ROW)).thenReturn(RECORD);
        when(processorGateway.process(context, RECORD)).thenReturn(RESULT);
        when(eventFactory.create(context, RECORD, RESULT)).thenThrow(new IllegalStateException("Field encryption failed"));

        assertThrows(IllegalStateException.class, () -> service.process(context));
        verifyNoInteractions(eventPublisher, failedMessagePublisher);
    }

    @Test
    void theDivertReasonNeverContainsThePayload() {
        when(recordParser.parse(ROW)).thenThrow(new InvalidMessageException("expected at least 3 fields"));

        ProcessingOutcome outcome = service.process(attempt(1));

        assertFalse(outcome.reason().contains("4111111111111111"));
    }

    @Test
    void parseFailureNeverReachesTheApi() {
        when(recordParser.parse(ROW)).thenThrow(new InvalidMessageException("cardNumber is required"));

        service.process(attempt(1));

        verify(processorGateway, never()).process(any(), any());
    }
}
