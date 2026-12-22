package pe.aravello.application.service;

import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import lombok.extern.jbosslog.JBossLog;
import pe.aravello.application.port.in.ProcessMessageUseCase;
import pe.aravello.application.port.out.EventPublisher;
import pe.aravello.application.port.out.MessagePublisher;
import pe.aravello.application.port.out.ProcessorGateway;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;

/**
 * Processes one inbound message: the processing service first, then the event, then the
 * outbound queue. Any step that throws stops the flow, so the inbound message is retried and
 * the steps before it run again: every downstream consumer must be idempotent.
 *
 * <p>Every status the service returns, {@code REJECTED} included, is a business outcome and is
 * forwarded like any other; only technical failures (exceptions) trigger a retry.
 */
@JBossLog
@ApplicationScoped
@RequiredArgsConstructor
public class ProcessMessageService implements ProcessMessageUseCase {

    private final ProcessorGateway processorGateway;
    private final EventPublisher eventPublisher;
    private final MessagePublisher messagePublisher;

    @Override
    public void process(MessageContext context) {
        log.debugf("Processing message, attempt %d", context.attempt());

        ProcessingResult result = processorGateway.process(context);
        eventPublisher.publish(context, result);
        messagePublisher.publish(context, result);

        log.infof("Message processed with status %s and forwarded", result.status());
    }
}
