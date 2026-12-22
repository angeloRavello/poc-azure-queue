package pe.aravello.application.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import pe.aravello.application.port.out.EventPublisher;
import pe.aravello.application.port.out.MessagePublisher;
import pe.aravello.application.port.out.ProcessorGateway;
import pe.aravello.domain.exception.MessageProcessingException;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ProcessMessageServiceTest {

    private static final MessageContext CONTEXT = new MessageContext("m-1", "c-1", 1, null, "{}");
    private static final ProcessingResult RESULT = new ProcessingResult("m-1", "PROCESSED", "hello world");

    @Mock
    ProcessorGateway processorGateway;
    @Mock
    EventPublisher eventPublisher;
    @Mock
    MessagePublisher messagePublisher;
    @InjectMocks
    ProcessMessageService service;

    @Test
    void callsProcessorThenKafkaThenQueue() {
        when(processorGateway.process(CONTEXT)).thenReturn(RESULT);

        service.process(CONTEXT);

        InOrder order = inOrder(processorGateway, eventPublisher, messagePublisher);
        order.verify(processorGateway).process(CONTEXT);
        order.verify(eventPublisher).publish(CONTEXT, RESULT);
        order.verify(messagePublisher).publish(CONTEXT, RESULT);
    }

    @Test
    void rejectedIsABusinessOutcomeAndIsForwarded() {
        ProcessingResult rejected = new ProcessingResult("m-1", "REJECTED", "invalid payload");
        when(processorGateway.process(CONTEXT)).thenReturn(rejected);

        service.process(CONTEXT);

        InOrder order = inOrder(eventPublisher, messagePublisher);
        order.verify(eventPublisher).publish(CONTEXT, rejected);
        order.verify(messagePublisher).publish(CONTEXT, rejected);
    }

    @Test
    void processorFailurePublishesNothing() {
        when(processorGateway.process(CONTEXT)).thenThrow(new MessageProcessingException("down", null));

        assertThrows(MessageProcessingException.class, () -> service.process(CONTEXT));

        verifyNoInteractions(eventPublisher, messagePublisher);
    }

    @Test
    void kafkaFailureSkipsTheQueue() {
        when(processorGateway.process(CONTEXT)).thenReturn(RESULT);
        doThrow(new MessageProcessingException("broker down", null)).when(eventPublisher).publish(any(), any());

        assertThrows(MessageProcessingException.class, () -> service.process(CONTEXT));

        verifyNoInteractions(messagePublisher);
    }
}
