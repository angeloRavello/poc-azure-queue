package pe.aravello.application.service;

import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import lombok.extern.jbosslog.JBossLog;
import pe.aravello.application.port.in.ProcessMessageUseCase;
import pe.aravello.application.port.out.GreetingGateway;
import pe.aravello.application.port.out.MessagePublisher;
import pe.aravello.domain.model.MessageContext;

@JBossLog
@ApplicationScoped
@RequiredArgsConstructor
public class ProcessMessageService implements ProcessMessageUseCase {

    private final GreetingGateway greetingGateway;
    private final MessagePublisher messagePublisher;

    @Override
    public void process(MessageContext context) {
        log.debugf("Processing message, attempt %d", context.attempt());

        String response = greetingGateway.greet(context);
        messagePublisher.publish(context, response);

        log.info("Message processed and forwarded");
    }
}
