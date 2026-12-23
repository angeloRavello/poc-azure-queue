package pe.aravello.application.service;

import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import lombok.extern.jbosslog.JBossLog;
import pe.aravello.application.port.in.ProcessMessageUseCase;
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

/**
 * Parses the message, calls API Procesor, builds the event (encrypting sensitive fields) and
 * sends it to Kafka. A message that cannot finish is diverted, with its original text, to the
 * failed-message queue:
 * <ul>
 *   <li>at once, when it cannot be parsed ({@link InvalidMessageException}): retrying is useless;</li>
 *   <li>on its last attempt, when anything else fails; earlier attempts throw, so the transport
 *       redelivers the message;</li>
 *   <li>without processing, when it was delivered more times than allowed.</li>
 * </ul>
 *
 * <p>A {@code REJECTED} status from API Procesor is a business outcome, not a failure: it goes to
 * Kafka like {@code PROCESSED}. Processing is at-least-once (a redelivered or diverted message
 * may already have reached API Procesor or Kafka), so downstream handling must be idempotent.
 */
@JBossLog
@ApplicationScoped
@RequiredArgsConstructor
public class ProcessMessageService implements ProcessMessageUseCase {

    private final RecordParser recordParser;
    private final ProcessorGateway processorGateway;
    private final ProcessedRecordEventFactory eventFactory;
    private final EventPublisher eventPublisher;
    private final FailedMessagePublisher failedMessagePublisher;
    private final RetryPolicy retryPolicy;

    @Override
    public ProcessingOutcome process(MessageContext context) {
        if (retryPolicy.isExhausted(context.attempt())) {
            return divert(context, "delivered " + context.attempt() + " times, above the limit of "
                    + retryPolicy.maxAttempts());
        }
        try {
            return ProcessingOutcome.processed(runFlow(context));
        } catch (InvalidMessageException e) {
            log.errorf("Invalid message: %s", e.getMessage());
            return divert(context, "invalid message: " + e.getMessage());
        } catch (RuntimeException e) {
            if (!retryPolicy.isLastAttempt(context.attempt())) {
                throw e;
            }
            log.errorf(e, "Processing failed on the last attempt (%d)", context.attempt());
            return divert(context, "failed on the last attempt: " + e.getMessage());
        }
    }

    private ProcessedRecordEvent runFlow(MessageContext context) {
        log.debugf("Processing message, attempt %d", context.attempt());
        CustomerRecord record = recordParser.parse(context.payload());
        ProcessingResult result = processorGateway.process(context, record);
        ProcessedRecordEvent event = eventFactory.create(context, record, result);
        eventPublisher.publish(context, event);
        log.infof("Message processed with status %s and sent to Kafka", result.status());
        return event;
    }

    /** If the failed-message queue is down too, this throws and the message is redelivered. */
    private ProcessingOutcome divert(MessageContext context, String reason) {
        failedMessagePublisher.publish(context);
        log.warnf("Message diverted to the failed-message queue: %s", reason);
        return ProcessingOutcome.diverted(reason);
    }
}
