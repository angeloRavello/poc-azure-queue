package pe.aravello.infrastructure.config;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

import java.time.Duration;

/**
 * Consumer tuning. Defaults are sized for a pod with 2 CPUs and 1.5 GiB of RAM whose work is
 * I/O bound (one REST call and one queue write per message).
 */
@ConfigMapping(prefix = "app.worker")
public interface WorkerConfig {

    /** Maximum messages processed in parallel by this instance. */
    @WithDefault("16")
    int concurrency();

    /** Maximum messages fetched per receive call. Azure caps this at 32. */
    @WithDefault("16")
    int batchSize();

    /** How long a received message stays hidden from other instances. Must exceed worst-case processing time. */
    @WithDefault("60s")
    Duration visibilityTimeout();

    /** Pause between polls when the queue is empty or a receive fails. */
    @WithDefault("2s")
    Duration emptyQueueBackoff();

    /**
     * Deliveries a message gets. A failure on the last one sends the original text to queue02
     * (failed messages) instead of waiting for another redelivery.
     */
    @WithDefault("5")
    int maxDeliveryAttempts();

    /** Time given to in-flight messages to finish on shutdown. */
    @WithDefault("20s")
    Duration shutdownGracePeriod();

    /**
     * Liveness fails when the poller has not completed a poll for this long. Must exceed the longest
     * legitimate wait: the slowest receive, or a full set of in-flight messages finishing.
     */
    @WithDefault("5m")
    Duration pollerStallTimeout();
}
