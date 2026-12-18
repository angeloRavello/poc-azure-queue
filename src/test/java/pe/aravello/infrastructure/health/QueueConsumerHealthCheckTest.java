package pe.aravello.infrastructure.health;

import org.eclipse.microprofile.health.HealthCheckResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import pe.aravello.infrastructure.config.WorkerConfig;
import pe.aravello.infrastructure.messaging.azure.AzureQueueConsumer;
import pe.aravello.infrastructure.messaging.azure.PollerStatus;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class QueueConsumerHealthCheckTest {

    private static final Duration STALL_TIMEOUT = Duration.ofMinutes(5);

    @Mock
    private AzureQueueConsumer consumer;

    @Mock
    private WorkerConfig config;

    @ParameterizedTest(name = "running={0}, alive={1}, sinceLastPoll={2}s, receiveOk={3} -> {4}")
    @CsvSource({
            // Healthy, including while Azure is unreachable: a restart would not fix an outage.
            "true,  true,  1,   true,  UP",
            "true,  true,  1,   false, UP",
            "true,  true,  300, true,  UP",
            // Restarting helps: the poller died or stopped polling.
            "true,  false, 1,   true,  DOWN",
            "true,  true,  301, true,  DOWN",
            // Not started yet, or draining on shutdown.
            "false, false, 999, false, UP",
    })
    void liveness(boolean running, boolean alive, long secondsSinceLastPoll, boolean receiveOk,
                  HealthCheckResponse.Status expected) {
        lenient().when(config.pollerStallTimeout()).thenReturn(STALL_TIMEOUT);
        when(consumer.status()).thenReturn(new PollerStatus(running, alive, Duration.ofSeconds(secondsSinceLastPoll), receiveOk));

        HealthCheckResponse response = new QueueConsumerLivenessCheck(consumer, config).call();

        assertEquals(expected, response.getStatus());
        assertEquals(QueueConsumerLivenessCheck.NAME, response.getName());
    }

    @ParameterizedTest(name = "running={0}, receiveOk={1} -> {2}")
    @CsvSource({
            "true,  true,  UP",
            "true,  false, DOWN",
            "false, true,  DOWN",
            "false, false, DOWN",
    })
    void readiness(boolean running, boolean receiveOk, HealthCheckResponse.Status expected) {
        when(consumer.status()).thenReturn(new PollerStatus(running, true, Duration.ZERO, receiveOk));

        HealthCheckResponse response = new QueueConsumerReadinessCheck(consumer).call();

        assertEquals(expected, response.getStatus());
        assertEquals(QueueConsumerReadinessCheck.NAME, response.getName());
    }

    @Test
    void livenessExposesPollerDetails() {
        when(config.pollerStallTimeout()).thenReturn(STALL_TIMEOUT);
        when(consumer.status()).thenReturn(new PollerStatus(true, true, Duration.ofSeconds(7), true));

        HealthCheckResponse response = new QueueConsumerLivenessCheck(consumer, config).call();

        assertEquals(7L, response.getData().orElseThrow().get("secondsSinceLastPoll"));
    }
}
