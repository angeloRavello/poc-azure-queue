package pe.aravello.infrastructure.messaging.azure;

import java.time.Duration;

/**
 * Point-in-time view of the queue poller, read by the health checks.
 *
 * @param running              the consumer was started and is not stopping
 * @param pollerAlive          the poller thread is still running
 * @param sinceLastPoll        time since the poller last finished a receive, successful or not
 * @param lastReceiveSucceeded whether the latest receive reached the queue
 */
public record PollerStatus(boolean running, boolean pollerAlive, Duration sinceLastPoll, boolean lastReceiveSucceeded) {
}
