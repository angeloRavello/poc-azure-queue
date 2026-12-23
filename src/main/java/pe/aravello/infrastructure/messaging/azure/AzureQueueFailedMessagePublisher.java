package pe.aravello.infrastructure.messaging.azure;

import io.quarkus.arc.profile.UnlessBuildProfile;
import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import lombok.extern.jbosslog.JBossLog;
import pe.aravello.application.port.out.FailedMessagePublisher;
import pe.aravello.domain.exception.MessageProcessingException;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.infrastructure.messaging.azure.queue02.Queue02Client;
import pe.aravello.infrastructure.messaging.mock.MockQueueProfile;

/** Stores failed messages in queue02 with their original text, byte for byte. */
@JBossLog
@ApplicationScoped
@UnlessBuildProfile(MockQueueProfile.NAME)
@RequiredArgsConstructor
public class AzureQueueFailedMessagePublisher implements FailedMessagePublisher {

    private final Queue02Client queue02Client;

    @Override
    public void publish(MessageContext source) {
        try {
            String messageId = queue02Client.send(source.payload());
            log.infof("Failed message stored in queue %s as %s", queue02Client.name(), messageId);
        } catch (RuntimeException e) {
            throw new MessageProcessingException("Failed to store the message in queue " + queue02Client.name(), e);
        }
    }
}
