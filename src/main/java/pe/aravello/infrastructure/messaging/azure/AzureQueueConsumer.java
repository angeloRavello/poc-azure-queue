package pe.aravello.infrastructure.messaging.azure;

import com.azure.storage.queue.models.QueueMessageItem;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.arc.profile.UnlessBuildProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import lombok.RequiredArgsConstructor;
import lombok.extern.jbosslog.JBossLog;
import pe.aravello.application.port.in.ProcessMessageUseCase;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.infrastructure.config.WorkerConfig;
import pe.aravello.infrastructure.logging.MessageLogContext;
import pe.aravello.infrastructure.messaging.azure.queue01.Queue01Client;
import pe.aravello.infrastructure.messaging.mock.MockQueueProfile;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Daemon that polls the inbound queue and hands each message to the use case.
 *
 * <p>Delivery is at-least-once: a message is deleted only after the use case succeeds. On failure it
 * becomes visible again after the visibility timeout and is retried, possibly by another instance.
 *
 * <p>Each message is processed end to end on a single worker thread, so the logging MDC set at the
 * start stays bound for the whole flow. Workers are a fixed pool of platform threads sized to
 * {@code worker.concurrency}: on Java 21 a virtual thread blocking inside {@code synchronized} pins
 * its carrier, and with 2 CPUs two pinned threads would stall the whole pod. A semaphore caps in-flight messages, and the poller only
 * fetches as many messages as there are free permits, so no message waits hidden in memory.
 */
@JBossLog
@ApplicationScoped
@UnlessBuildProfile(MockQueueProfile.NAME)
@RequiredArgsConstructor
public class AzureQueueConsumer {

    private static final int AZURE_MAX_BATCH = 32;

    private final Queue01Client queueClient;
    private final ProcessMessageUseCase processMessageUseCase;
    private final WorkerConfig config;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private Semaphore permits;
    private ExecutorService workers;
    private Thread poller;
    // Written only by the poller, read by health checks.
    private volatile long lastPollNanos;
    private volatile boolean lastReceiveSucceeded;

    void onStart(@Observes StartupEvent event) {
        permits = new Semaphore(config.concurrency());
        // The semaphore keeps tasks at or below the pool size, so the pool's queue never holds messages.
        workers = Executors.newFixedThreadPool(config.concurrency(), Thread.ofPlatform().name("queue01-worker-", 0).factory());
        lastPollNanos = System.nanoTime();
        running.set(true);
        poller = Thread.ofPlatform().name("queue01-poller").start(this::pollLoop);
        log.infof("Consuming queue %s (concurrency=%d, batchSize=%d, visibilityTimeout=%s)",
                queueClient.name(), config.concurrency(), config.batchSize(), config.visibilityTimeout());
    }

    void onStop(@Observes ShutdownEvent event) {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        log.info("Stopping consumer, waiting for in-flight messages");
        long deadline = System.nanoTime() + config.shutdownGracePeriod().toNanos();
        poller.interrupt();
        try {
            // Let the poller dispatch whatever its current receive returns before workers stop accepting tasks.
            poller.join(config.shutdownGracePeriod());
            workers.shutdown();
            if (!workers.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                log.warn("Grace period elapsed; unfinished messages will be redelivered after their visibility timeout");
                workers.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            workers.shutdownNow();
        }
    }

    private void pollLoop() {
        while (running.get()) {
            int reserved = 0;
            try {
                reserved = reservePermits();
                List<QueueMessageItem> messages = receive(reserved);
                permits.release(reserved - messages.size());
                reserved = 0;
                recordPoll(true);

                if (messages.isEmpty()) {
                    Thread.sleep(config.emptyQueueBackoff());
                    continue;
                }
                messages.forEach(message -> workers.execute(() -> handle(message)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException e) {
                permits.release(reserved);
                recordPoll(false);
                log.error("Failed to receive messages; backing off", e);
                if (!sleepQuietly()) {
                    break;
                }
            }
        }
        log.info("Poller stopped");
    }

    /**
     * Snapshot for health checks. A poll counts whether the receive succeeded or failed, so an Azure
     * outage shows up as {@code lastReceiveSucceeded=false}, not as a stalled poller.
     */
    public PollerStatus status() {
        return new PollerStatus(
                running.get(),
                poller != null && poller.isAlive(),
                Duration.ofNanos(System.nanoTime() - lastPollNanos),
                lastReceiveSucceeded);
    }

    private void recordPoll(boolean receiveSucceeded) {
        lastReceiveSucceeded = receiveSucceeded;
        lastPollNanos = System.nanoTime();
    }

    /** Blocks until at least one permit is free, then takes as many as one batch can use. */
    private int reservePermits() throws InterruptedException {
        permits.acquire();
        int wanted = Math.min(Math.min(config.batchSize(), AZURE_MAX_BATCH), config.concurrency());
        int extra = 0;
        while (extra < wanted - 1 && permits.tryAcquire()) {
            extra++;
        }
        return extra + 1;
    }

    private List<QueueMessageItem> receive(int maxMessages) {
        return queueClient.receive(maxMessages, config.visibilityTimeout());
    }

    private void handle(QueueMessageItem message) {
        try {
            MessageContext context = toContext(message);
            // The MDC must wrap the catch below: try-with-resources closes before its own catch runs.
            try (var ignored = MessageLogContext.open(context)) {
                processOrDiscard(message, context);
            }
        } catch (RuntimeException e) {
            log.errorf(e, "Cannot read message %s; it will be redelivered", message.getMessageId());
        } finally {
            permits.release();
        }
    }

    private void processOrDiscard(QueueMessageItem message, MessageContext context) {
        try {
            if (context.attempt() > config.maxDeliveryAttempts()) {
                log.errorf("Discarding poison message after %d attempts, payload=%s", context.attempt() - 1, context.payload());
                delete(message);
                return;
            }
            processMessageUseCase.process(context);
            delete(message);
        } catch (RuntimeException e) {
            log.errorf(e, "Processing failed on attempt %d; message will be redelivered", context.attempt());
        }
    }

    private void delete(QueueMessageItem message) {
        queueClient.delete(message);
    }

    private static MessageContext toContext(QueueMessageItem message) {
        return new MessageContext(
                message.getMessageId(),
                // Azure Storage Queue has no headers; the message id is stable across retries and pods.
                message.getMessageId(),
                message.getDequeueCount(),
                message.getInsertionTime(),
                message.getBody().toString());
    }

    private boolean sleepQuietly() {
        try {
            Thread.sleep(config.emptyQueueBackoff());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
