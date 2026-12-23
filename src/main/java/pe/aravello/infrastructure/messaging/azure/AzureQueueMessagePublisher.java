package pe.aravello.infrastructure.messaging.azure;

import io.quarkus.arc.profile.UnlessBuildProfile;
import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import lombok.extern.jbosslog.JBossLog;
import pe.aravello.application.port.out.MessagePublisher;
import pe.aravello.domain.exception.MessageProcessingException;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;
import pe.aravello.infrastructure.messaging.OutboundPayloadSerializer;
import pe.aravello.infrastructure.messaging.azure.queue02.Queue02Client;
import pe.aravello.infrastructure.messaging.mock.MockQueueProfile;

@JBossLog
@ApplicationScoped
@UnlessBuildProfile(MockQueueProfile.NAME)
@RequiredArgsConstructor
public class AzureQueueMessagePublisher implements MessagePublisher {

    private final Queue02Client queue02Client;
    private final OutboundPayloadSerializer serializer;

    @Override
    public void publish(MessageContext source, ProcessingResult result) {
        String payload = serializer.toJson(result);
        try {
            String messageId = queue02Client.send(payload);
            log.debugf("Published message %s to queue %s", messageId, queue02Client.name());
        } catch (RuntimeException e) {
            throw new MessageProcessingException("Failed to publish to queue " + queue02Client.name(), e);
        }
    }
}
