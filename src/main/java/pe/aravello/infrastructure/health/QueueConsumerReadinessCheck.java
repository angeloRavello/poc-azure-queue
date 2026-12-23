package pe.aravello.infrastructure.health;

import io.quarkus.arc.profile.UnlessBuildProfile;
import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;
import pe.aravello.infrastructure.messaging.azure.AzureQueueConsumer;
import pe.aravello.infrastructure.messaging.azure.PollerStatus;
import pe.aravello.infrastructure.messaging.mock.MockQueueProfile;

/**
 * Up once the consumer is running and its latest receive reached the queue.
 *
 * <p>The pod gets no traffic through a Service, so readiness does not route anything. It gates
 * rolling updates instead: a release with a wrong connection string or queue name never becomes
 * ready, and the rollout stops before the old pods are replaced.
 */
@Readiness
@ApplicationScoped
@UnlessBuildProfile(MockQueueProfile.NAME)
@RequiredArgsConstructor
public class QueueConsumerReadinessCheck implements HealthCheck {

    static final String NAME = "queue01-consumer";

    private final AzureQueueConsumer consumer;

    @Override
    public HealthCheckResponse call() {
        PollerStatus status = consumer.status();
        return HealthCheckResponse.named(NAME)
                .status(status.running() && status.lastReceiveSucceeded())
                .withData("running", status.running())
                .withData("lastReceiveSucceeded", status.lastReceiveSucceeded())
                .build();
    }
}
