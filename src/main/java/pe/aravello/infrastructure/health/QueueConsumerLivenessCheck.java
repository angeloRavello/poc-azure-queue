package pe.aravello.infrastructure.health;

import io.quarkus.arc.profile.UnlessBuildProfile;
import jakarta.enterprise.context.ApplicationScoped;
import lombok.RequiredArgsConstructor;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Liveness;
import pe.aravello.infrastructure.config.WorkerConfig;
import pe.aravello.infrastructure.messaging.azure.AzureQueueConsumer;
import pe.aravello.infrastructure.messaging.azure.PollerStatus;
import pe.aravello.infrastructure.messaging.mock.MockQueueProfile;

/**
 * Fails only when restarting the pod would help: the poller thread died, or it has not finished a
 * poll within {@code app.worker.poller-stall-timeout}.
 *
 * <p>Receive failures do not count. If Azure is down, every replica would fail together and
 * restarting them would not fix it; that case is reported by {@link QueueConsumerReadinessCheck}.
 */
@Liveness
@ApplicationScoped
@UnlessBuildProfile(MockQueueProfile.NAME)
@RequiredArgsConstructor
public class QueueConsumerLivenessCheck implements HealthCheck {

    static final String NAME = "queue01-poller";

    private final AzureQueueConsumer consumer;
    private final WorkerConfig config;

    @Override
    public HealthCheckResponse call() {
        PollerStatus status = consumer.status();
        // Before start and while draining on shutdown there is nothing to restart.
        boolean stalled = status.sinceLastPoll().compareTo(config.pollerStallTimeout()) > 0;
        boolean up = !status.running() || (status.pollerAlive() && !stalled);
        return HealthCheckResponse.named(NAME)
                .status(up)
                .withData("running", status.running())
                .withData("pollerAlive", status.pollerAlive())
                .withData("secondsSinceLastPoll", status.sinceLastPoll().toSeconds())
                .build();
    }
}
