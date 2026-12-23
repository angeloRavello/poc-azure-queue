package pe.aravello.infrastructure.messaging.mock;

import io.quarkus.arc.profile.IfBuildProfile;
import jakarta.enterprise.context.ApplicationScoped;
import lombok.extern.jbosslog.JBossLog;
import pe.aravello.application.port.out.FailedMessagePublisher;
import pe.aravello.domain.model.MessageContext;

/**
 * Stands in for the queue02 publisher in the {@code mock-queue} profile. It logs only the size:
 * the original text may hold sensitive data in clear text.
 */
@JBossLog
@ApplicationScoped
@IfBuildProfile(MockQueueProfile.NAME)
public class MockQueueFailedMessagePublisher implements FailedMessagePublisher {

    @Override
    public void publish(MessageContext source) {
        log.infof("[mock] Failed message stored in queue02 (%d characters, original text)", source.payload().length());
    }
}
