package pe.aravello.infrastructure.messaging.azure;

import com.azure.core.util.BinaryData;
import com.azure.storage.queue.models.QueueMessageItem;
import org.jboss.logging.MDC;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import pe.aravello.application.port.in.ProcessMessageUseCase;
import pe.aravello.domain.model.MessageContext;
import pe.aravello.infrastructure.config.WorkerConfig;
import pe.aravello.infrastructure.logging.MessageLogContext;
import pe.aravello.infrastructure.messaging.azure.queue01.Queue01Client;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AzureQueueConsumerTest {

    private static final long WAIT_MS = 2_000;
    private static final Duration VISIBILITY_TIMEOUT = Duration.ofSeconds(30);
    private static final OffsetDateTime ENQUEUED_AT = OffsetDateTime.of(2026, 1, 1, 10, 0, 0, 0, ZoneOffset.UTC);

    @Mock
    private Queue01Client queueClient;

    @Mock
    private ProcessMessageUseCase useCase;

    @Mock
    private WorkerConfig config;

    private AzureQueueConsumer consumer;

    @BeforeEach
    void setUp() {
        lenient().when(queueClient.name()).thenReturn("queue01");
        lenient().when(config.visibilityTimeout()).thenReturn(VISIBILITY_TIMEOUT);
        lenient().when(config.maxDeliveryAttempts()).thenReturn(5);
        configure(4, 16, Duration.ofMillis(10), Duration.ofSeconds(5));
        consumer = new AzureQueueConsumer(queueClient, useCase, config);
    }

    @AfterEach
    void tearDown() {
        consumer.onStop(null);
    }

    @Test
    void processesMessageWithItsContextAndDeletesIt() {
        QueueMessageItem message = message("id-1", 1, "{\"name\":\"world\"}");
        stubReceive(List.of(message));
        AtomicReference<Object> messageIdInMdc = new AtomicReference<>();
        doAnswer(invocation -> {
            messageIdInMdc.set(MDC.get(MessageLogContext.MESSAGE_ID));
            return null;
        }).when(useCase).process(any());

        consumer.onStart(null);

        verify(queueClient, timeout(WAIT_MS)).delete(message);
        ArgumentCaptor<MessageContext> context = ArgumentCaptor.forClass(MessageContext.class);
        verify(useCase).process(context.capture());
        assertEquals(new MessageContext("id-1", "id-1", 1, ENQUEUED_AT, "{\"name\":\"world\"}"), context.getValue());
        assertEquals("id-1", messageIdInMdc.get());
    }

    @Test
    void processesMessagesOnPlatformThreads() {
        QueueMessageItem message = message("id-1", 1, "payload");
        stubReceive(List.of(message));
        AtomicReference<Thread> worker = new AtomicReference<>();
        doAnswer(invocation -> {
            worker.set(Thread.currentThread());
            return null;
        }).when(useCase).process(any());

        consumer.onStart(null);

        verify(queueClient, timeout(WAIT_MS)).delete(message);
        // Java 21 pins virtual threads inside synchronized blocks; the deployment runs on Java 21.
        assertFalse(worker.get().isVirtual());
        assertTrue(worker.get().getName().startsWith("queue01-worker-"));
    }

    @Test
    void keepsMessageWhenProcessingFailsAndReleasesItsSlot() {
        configure(1, 16, Duration.ofMillis(10), Duration.ofSeconds(5));
        QueueMessageItem failing = message("id-1", 1, "bad");
        QueueMessageItem next = message("id-2", 1, "good");
        stubReceive(List.of(failing), List.of(next));
        doThrow(new IllegalStateException("boom")).when(useCase).process(contextFor("id-1"));

        consumer.onStart(null);

        verify(queueClient, timeout(WAIT_MS)).delete(next);
        verify(queueClient, never()).delete(failing);
    }

    @Test
    void failureIsLoggedWithMessageIdInMdc() {
        QueueMessageItem failing = message("id-1", 1, "bad");
        stubReceive(List.of(failing));
        doThrow(new IllegalStateException("boom")).when(useCase).process(any());
        CountDownLatch logged = new CountDownLatch(1);
        AtomicReference<Object> messageIdInMdc = new AtomicReference<>();
        Logger logger = Logger.getLogger(AzureQueueConsumer.class.getName());
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord logRecord) {
                if (String.valueOf(logRecord.getMessage()).startsWith("Processing failed")) {
                    messageIdInMdc.set(MDC.get(MessageLogContext.MESSAGE_ID));
                    logged.countDown();
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            consumer.onStart(null);
            awaitLatch(logged);
        } finally {
            logger.removeHandler(handler);
        }

        assertEquals("id-1", messageIdInMdc.get());
    }

    @Test
    void unreadableMessageIsLeftInQueueAndReleasesItsSlot() {
        configure(1, 16, Duration.ofMillis(10), Duration.ofSeconds(5));
        QueueMessageItem unreadable = new QueueMessageItem().setMessageId("id-1").setDequeueCount(1L);
        QueueMessageItem next = message("id-2", 1, "good");
        stubReceive(List.of(unreadable), List.of(next));

        consumer.onStart(null);

        verify(queueClient, timeout(WAIT_MS)).delete(next);
        verify(queueClient, never()).delete(unreadable);
        verify(useCase).process(contextFor("id-2"));
    }

    @Test
    void discardsPoisonMessageWithoutProcessingIt() {
        QueueMessageItem poison = message("id-1", 6, "poison");
        stubReceive(List.of(poison));

        consumer.onStart(null);

        verify(queueClient, timeout(WAIT_MS)).delete(poison);
        verify(useCase, never()).process(any());
    }

    @Test
    void processesMessageOnLastAllowedAttempt() {
        QueueMessageItem message = message("id-1", 5, "last chance");
        stubReceive(List.of(message));

        consumer.onStart(null);

        verify(queueClient, timeout(WAIT_MS)).delete(message);
        verify(useCase).process(contextFor("id-1"));
    }

    @Test
    void keepsPollingAfterReceiveFailure() {
        QueueMessageItem message = message("id-1", 1, "payload");
        when(queueClient.receive(anyInt(), eq(VISIBILITY_TIMEOUT)))
                .thenThrow(new IllegalStateException("network down"))
                .thenReturn(List.of(message))
                .thenReturn(List.of());

        consumer.onStart(null);

        verify(queueClient, timeout(WAIT_MS)).delete(message);
    }

    @Test
    void neverRequestsMoreThanAzureBatchLimit() {
        configure(64, 50, Duration.ofMillis(10), Duration.ofSeconds(5));
        stubReceive();

        consumer.onStart(null);

        verify(queueClient, timeout(WAIT_MS).atLeastOnce()).receive(32, VISIBILITY_TIMEOUT);
    }

    @Test
    void requestsOnlyAsManyMessagesAsFreeSlots() throws InterruptedException {
        configure(2, 16, Duration.ofMillis(10), Duration.ofSeconds(5));
        QueueMessageItem slow = message("id-1", 1, "slow");
        stubReceive(List.of(slow));
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> release.await(WAIT_MS, TimeUnit.MILLISECONDS)).when(useCase).process(any());

        consumer.onStart(null);

        verify(queueClient, timeout(WAIT_MS)).receive(2, VISIBILITY_TIMEOUT);
        verify(queueClient, timeout(WAIT_MS).atLeastOnce()).receive(1, VISIBILITY_TIMEOUT);
        release.countDown();
        verify(queueClient, timeout(WAIT_MS)).delete(slow);
    }

    @Test
    void stopWaitsForInFlightMessages() {
        QueueMessageItem message = message("id-1", 1, "payload");
        stubReceive(List.of(message));
        CountDownLatch started = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            Thread.sleep(200);
            return null;
        }).when(useCase).process(any());

        consumer.onStart(null);
        awaitLatch(started);
        consumer.onStop(null);

        verify(queueClient).delete(message);
    }

    @Test
    void stopDispatchesMessagesReturnedByAnInFlightReceive() {
        QueueMessageItem message = message("id-1", 1, "payload");
        CountDownLatch receiving = new CountDownLatch(1);
        when(queueClient.receive(anyInt(), eq(VISIBILITY_TIMEOUT))).thenAnswer(invocation -> {
            receiving.countDown();
            // Simulates an HTTP call that ignores interruption and still returns messages.
            while (!Thread.currentThread().isInterrupted()) {
                Thread.onSpinWait();
            }
            return List.of(message);
        });

        consumer.onStart(null);
        awaitLatch(receiving);
        consumer.onStop(null);

        verify(queueClient).delete(message);
    }

    @Test
    void stopAbandonsMessagesThatOutliveGracePeriod() {
        configure(1, 16, Duration.ofMillis(10), Duration.ofMillis(100));
        QueueMessageItem stuck = message("id-1", 1, "stuck");
        stubReceive(List.of(stuck));
        CountDownLatch started = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                throw new IllegalStateException("interrupted by forced shutdown", e);
            }
            return null;
        }).when(useCase).process(any());

        consumer.onStart(null);
        awaitLatch(started);
        consumer.onStop(null);

        verify(queueClient, after(200).never()).delete(stuck);
    }

    @Test
    void stopEndsPollerDuringReceiveBackoff() {
        configure(4, 16, Duration.ofSeconds(30), Duration.ofSeconds(5));
        when(queueClient.receive(anyInt(), eq(VISIBILITY_TIMEOUT))).thenThrow(new IllegalStateException("network down"));

        consumer.onStart(null);
        verify(queueClient, timeout(WAIT_MS)).receive(anyInt(), eq(VISIBILITY_TIMEOUT));
        consumer.onStop(null);
        clearInvocations(queueClient);

        verify(queueClient, after(100).never()).receive(anyInt(), any());
    }

    @Test
    void stopForcesShutdownWhenCallingThreadIsInterrupted() {
        stubReceive();
        consumer.onStart(null);
        verify(queueClient, timeout(WAIT_MS).atLeastOnce()).receive(anyInt(), eq(VISIBILITY_TIMEOUT));

        Thread.currentThread().interrupt();
        consumer.onStop(null);

        assertTrue(Thread.interrupted(), "interrupt flag must be restored");
    }

    @Test
    void stopWithoutStartIsNoOp() {
        consumer.onStop(null);
        consumer.onStop(null);

        verify(queueClient, never()).receive(anyInt(), any());
    }

    @Test
    void statusBeforeStartIsNotRunning() {
        PollerStatus status = consumer.status();

        assertFalse(status.running());
        assertFalse(status.pollerAlive());
        assertFalse(status.lastReceiveSucceeded());
    }

    @Test
    void statusReportsSuccessfulPoll() {
        stubReceive();

        consumer.onStart(null);
        verify(queueClient, timeout(WAIT_MS).atLeastOnce()).receive(anyInt(), eq(VISIBILITY_TIMEOUT));

        awaitStatus(status -> status.lastReceiveSucceeded());
        PollerStatus status = consumer.status();
        assertTrue(status.running());
        assertTrue(status.pollerAlive());
        assertTrue(status.sinceLastPoll().compareTo(Duration.ofSeconds(1)) < 0);
    }

    @Test
    void statusReportsFailedReceiveAsAPollThatDidNotReachTheQueue() {
        configure(4, 16, Duration.ofSeconds(30), Duration.ofSeconds(5));
        when(queueClient.receive(anyInt(), eq(VISIBILITY_TIMEOUT))).thenThrow(new IllegalStateException("network down"));

        consumer.onStart(null);
        verify(queueClient, timeout(WAIT_MS)).receive(anyInt(), eq(VISIBILITY_TIMEOUT));

        PollerStatus status = consumer.status();
        assertTrue(status.pollerAlive());
        assertFalse(status.lastReceiveSucceeded());
    }

    @Test
    void statusReportsDeadPoller() {
        when(queueClient.receive(anyInt(), eq(VISIBILITY_TIMEOUT))).thenThrow(new StackOverflowError("simulated"));

        consumer.onStart(null);

        awaitStatus(status -> !status.pollerAlive());
        assertTrue(consumer.status().running());
    }

    @Test
    void statusAfterStopIsNotRunning() {
        stubReceive();
        consumer.onStart(null);
        verify(queueClient, timeout(WAIT_MS).atLeastOnce()).receive(anyInt(), eq(VISIBILITY_TIMEOUT));

        consumer.onStop(null);

        assertFalse(consumer.status().running());
        assertFalse(consumer.status().pollerAlive());
    }

    private void awaitStatus(java.util.function.Predicate<PollerStatus> condition) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
        while (!condition.test(consumer.status())) {
            assertTrue(System.nanoTime() < deadline, "timed out waiting for poller status");
            Thread.onSpinWait();
        }
    }

    private void configure(int concurrency, int batchSize, Duration backoff, Duration gracePeriod) {
        lenient().when(config.concurrency()).thenReturn(concurrency);
        lenient().when(config.batchSize()).thenReturn(batchSize);
        lenient().when(config.emptyQueueBackoff()).thenReturn(backoff);
        lenient().when(config.shutdownGracePeriod()).thenReturn(gracePeriod);
    }

    /** Returns each batch once, in order, then an empty queue forever. */
    @SafeVarargs
    private void stubReceive(List<QueueMessageItem>... batches) {
        Deque<List<QueueMessageItem>> pending = new ArrayDeque<>(List.of(batches));
        when(queueClient.receive(anyInt(), eq(VISIBILITY_TIMEOUT))).thenAnswer(invocation -> {
            List<QueueMessageItem> next = pending.poll();
            return next != null ? next : List.of();
        });
    }

    private static MessageContext contextFor(String messageId) {
        return org.mockito.ArgumentMatchers.argThat(context -> context != null && messageId.equals(context.messageId()));
    }

    private static QueueMessageItem message(String id, long dequeueCount, String body) {
        return new QueueMessageItem()
                .setMessageId(id)
                .setPopReceipt("receipt-" + id)
                .setDequeueCount(dequeueCount)
                .setInsertionTime(ENQUEUED_AT)
                .setBody(BinaryData.fromString(body));
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(WAIT_MS, TimeUnit.MILLISECONDS), "timed out waiting for worker");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
