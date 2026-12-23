package pe.aravello.infrastructure.messaging.mock;

import io.quarkus.arc.profile.IfBuildProfile;
import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import lombok.extern.jbosslog.JBossLog;
import pe.aravello.application.port.out.MessagePublisher;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.domain.model.ProcessingResult;
import pe.aravello.infrastructure.messaging.OutboundPayloadSerializer;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Stands in for the queue02 publisher in the {@code mock-queue} profile: it logs the payload
 * instead of sending it, and keeps it until {@link MockQueueResource} hands it back to the caller.
 */
@JBossLog
@ApplicationScoped
@IfBuildProfile(MockQueueProfile.NAME)
@RequiredArgsConstructor
public class MockQueueMessagePublisher implements MessagePublisher {

    private final OutboundPayloadSerializer serializer;
    private final Map<String, String> published = new ConcurrentHashMap<>();

    @Override
    public void publish(MessageContext source, ProcessingResult result) {
        String payload = serializer.toJson(result);
        published.put(source.messageId(), payload);
        log.infof("[mock] Message published to queue02: %s", payload);
    }

    /** Returns and forgets the payload published for {@code messageId}, so nothing accumulates. */
    Optional<String> take(String messageId) {
        return Optional.ofNullable(published.remove(messageId));
    }
}
