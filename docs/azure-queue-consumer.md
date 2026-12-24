# How `AzureQueueConsumer` works and why it is built this way

> Spanish version: [azure-queue-consumer.es.md](azure-queue-consumer.es.md)

`AzureQueueConsumer` (`src/main/java/pe/aravello/infrastructure/messaging/azure/AzureQueueConsumer.java`) is the daemon that reads `queue01` and hands each message to the use case. This document explains its design, walks through the code, lists the cases it covers, and states its trade-offs honestly.

No queue consumer is "the best" in the abstract. This one is the best fit for the constraints of this project:

| Constraint | Consequence for the design |
|---|---|
| Azure Storage Queue, official SDK, no Camel | Azure Storage Queue has no push mode, so the consumer must **poll**. |
| Several replicas consume the same queue | Rely on Azure's **visibility timeout** for competing consumers, and accept **at-least-once** delivery. |
| 2 CPUs and 1.5 GiB per pod | **Bound** the work in flight and never hold messages that cannot be processed yet. |
| Work is I/O bound (one REST call and one Kafka send) | Block on I/O in a **bounded pool of platform threads**, one message per thread. |
| Runtime is **Java 21** | **No virtual threads**: on Java 21 they pin their carrier inside `synchronized` (see section 7). |
| Logs must be correlated per message | Process each message **end to end on one thread**, so the logging MDC stays valid. |
| Kubernetes stops pods at any time | **Graceful shutdown** that finishes in-flight work within a deadline. |

## 1. Azure Storage Queue semantics the design relies on

- **Receive hides, it does not remove.** `receiveMessages(n, visibilityTimeout)` returns up to `n` messages (maximum 32) and hides them from every other consumer for `visibilityTimeout`. Each received message carries a `popReceipt`.
- **Delete needs the popReceipt.** A message is gone only after `deleteMessage(id, popReceipt)`. If nobody deletes it, it becomes visible again when the timeout expires, and any replica can receive it.
- **`dequeueCount` is maintained by the service.** It increases on every receive, across all replicas. That makes it a reliable attempt counter with no extra state.
- **No headers, no dead-letter queue.** A message is only its body (up to 64 KB) plus service fields. Unlike Service Bus, there is no built-in poison handling, so the use case implements it (section 3.5).

Together these give **competing consumers for free**: replicas never coordinate with each other, and the visibility timeout ensures a message is processed by one replica at a time, as long as processing finishes before the timeout.

## 2. Threading model

```
                       ┌───────────── Semaphore(concurrency) ─────────────┐
                       │  permits = free processing slots in this pod      │
                       └───────────────────────────────────────────────────┘
                             ▲ acquire                      │ release
                             │                              ▼
StartupEvent ──► queue01-poller (1 platform thread)    queue01-worker-N (fixed pool of `concurrency` threads)
                  loop:                                  handle(message):
                   1. reserve k permits                    open MDC(messageId)
                   2. receive(k) from Azure                  use case → delete
                   3. return unused permits                  failure → log, keep in queue
                   4. submit each message ──────────────►    (the use case diverts poison to queue02)
                   5. empty? sleep(backoff)                close MDC, release permit
```

- **One poller** talks to Azure to fetch messages. A single fetcher keeps the number of receive calls low and makes permit accounting simple.
- **One worker thread per message** runs the whole flow: use case, REST call, Kafka send, delete. Workers come from a fixed pool of `app.worker.concurrency` platform threads. The semaphore never lets more messages in than the pool has threads, so the pool's queue stays empty and no message waits hidden in memory.
- **A semaphore is the only concurrency control.** Its permits are the processing slots of the pod (`app.worker.concurrency`, default 16).

## 3. Code walkthrough

### 3.1 Startup: `onStart`

```java
void onStart(@Observes StartupEvent event) {
    permits = new Semaphore(config.concurrency());
    workers = Executors.newFixedThreadPool(config.concurrency(), Thread.ofPlatform().name("queue01-worker-", 0).factory());
    running.set(true);
    poller = Thread.ofPlatform().name("queue01-poller").start(this::pollLoop);
}
```

- Observing `StartupEvent` starts the daemon as soon as Quarkus is ready, with no HTTP trigger and no scheduler.
- Resources are created here, not in the constructor. Start and stop live in matching lifecycle events (`StartupEvent`, `ShutdownEvent`), and the constructor only receives dependencies. That keeps the bean free of side effects at creation and lets tests construct it without starting threads.
- Named threads (`queue01-poller`, `queue01-worker-N`) appear in logs and thread dumps, which makes production debugging much easier.

### 3.2 The poll loop: `pollLoop`

```java
while (running.get()) {
    int reserved = 0;
    try {
        reserved = reservePermits();
        List<QueueMessageItem> messages = receive(reserved);
        permits.release(reserved - messages.size());
        reserved = 0;
        if (messages.isEmpty()) {
            Thread.sleep(config.emptyQueueBackoff());
            continue;
        }
        messages.forEach(message -> workers.execute(() -> handle(message)));
    } catch (InterruptedException e) { ... break; }
      catch (RuntimeException e) { permits.release(reserved); ... sleepQuietly() ... }
}
```

The key idea is **reserve first, receive second**. The poller never asks Azure for more messages than it can start processing right away.

Why it matters: a received message starts its visibility timeout immediately. If the pod received 32 messages but could only process 16, the other 16 would wait in memory while their timeout runs out. They could then reappear in the queue and be processed twice, by this pod and another one. Reserving first rules that out.

The bookkeeping is exact in every path:

- **Fewer messages than reserved:** `permits.release(reserved - messages.size())` returns the unused slots at once.
- **Each received message keeps one permit** until its worker finishes (`finally { permits.release(); }` in `handle`).
- **Receive fails:** the `RuntimeException` branch returns all reserved permits (`reserved` is only reset to 0 after a successful receive).
- **Empty queue or failure:** the poller sleeps `emptyQueueBackoff` (default 2 s) instead of spinning against Azure.

### 3.3 Reserving permits: `reservePermits`

```java
permits.acquire();                       // block until at least one slot is free
int wanted = Math.min(Math.min(config.batchSize(), AZURE_MAX_BATCH), config.concurrency());
int extra = 0;
while (extra < wanted - 1 && permits.tryAcquire()) {
    extra++;
}
return extra + 1;
```

- `acquire()` blocks while the pod is saturated. That is the **backpressure**: when all slots are busy, the poller stops calling Azure.
- After that it takes as many extra permits as are free right now, up to the batch size. It never waits for a full batch, because waiting would leave free slots idle.
- `wanted` honors three limits at once: the configured batch size, Azure's maximum of 32, and the pod's concurrency.

### 3.4 Processing one message: `handle` and `process`

```java
private void handle(QueueMessageItem message) {
    try {
        MessageContext context = toContext(message);
        try (var ignored = MessageLogContext.open(context)) {
            process(message, context);
        }
    } catch (RuntimeException e) {
        log.errorf(e, "Cannot read message %s; it will be redelivered", message.getMessageId());
    } finally {
        permits.release();
    }
}

private void process(QueueMessageItem message, MessageContext context) {
    try {
        // Returning normally means processed or diverted to queue02: either way it is done.
        processMessageUseCase.process(context);
        delete(message);
    } catch (RuntimeException e) {
        log.errorf(e, "Processing failed on attempt %d; message will be redelivered", context.attempt());
    }
}
```

Each layer has one job:

1. **`toContext`** turns the Azure `QueueMessageItem` into the domain record `MessageContext`. From this point on, the application layer never sees an Azure type. `correlationId` is the message id, because it stays the same across retries and replicas.
2. **`MessageLogContext.open`** binds `messageId` and `correlationId` to the MDC. Every log line of this message, including those from the use case, the REST adapter and the publisher, carries the id.
3. **`process`** calls the use case and deletes the message when it returns. The retry and poison policy is not here: it lives in the use case (see 3.5).
4. **`finally { permits.release(); }`** frees the slot whatever happens.

The two nested `try` blocks are deliberate:

- A `try`-with-resources closes its resource **before** its own `catch` runs. If the failure were caught at the same level as the MDC, the error log would be written with the MDC already cleared, so the most important log line would have no `messageId`. Catching inside `process` keeps the error log within the MDC scope.
- The outer `catch` covers a message that cannot be mapped (for example, one without a body). Without it, the permit would leak and the pod would lose a processing slot for good.

**On failure, nothing is done on purpose.** The message is neither deleted nor updated. Its visibility timeout expires, Azure makes it visible again with `dequeueCount + 1`, and any replica retries it. Retrying costs no code and no extra Azure calls.

### 3.5 Delivery policy

| Situation | Action | Result |
|---|---|---|
| Use case succeeds | `delete` | Processed once (unless the delete fails, see trade-offs) |
| Use case throws | Log, keep the message | Retried after `visibilityTimeout`, possibly on another pod |
| Message cannot be mapped | Log, keep the message | Retried; slot released |

The use case decides success or failure by returning normally or throwing. The consumer needs no knowledge of the business logic, and it no longer deletes poison messages: **the retry policy lives in `ProcessMessageService`** (`RetryPolicy`, built from `app.worker.max-delivery-attempts`, default 5), which receives the delivery number in `MessageContext.attempt()`:

| Situation in the use case | Action | Result |
|---|---|---|
| Row cannot be parsed (`InvalidMessageException`) | Divert at once | The original text goes to `queue02`, the use case returns, the consumer deletes the message. Retrying cannot fix it |
| Any other failure, attempt below the limit | Throw | The consumer keeps the message and it is redelivered after `visibilityTimeout` |
| Any other failure on the last attempt (`dequeueCount == max`) | Divert | Same as above: stored in `queue02`, then deleted from `queue01` |
| `dequeueCount > max` | Divert without processing | Covers a message whose earlier attempts crashed the pod |
| `queue02` itself fails while diverting | Throw | The message is redelivered; nothing is lost |

Diverting means publishing the original text, unchanged, to `queue02` (`FailedMessagePublisher`), so another flow can reprocess it. The use case returns a `ProcessingOutcome` (`PROCESSED` or `DIVERTED`, see [mock-queue.md](mock-queue.md)); the consumer ignores it and deletes in both cases.

### 3.6 Shutdown: `onStop`

```java
if (!running.compareAndSet(true, false)) return;     // idempotent
long deadline = System.nanoTime() + config.shutdownGracePeriod().toNanos();
poller.interrupt();
poller.join(config.shutdownGracePeriod());          // 1. let the poller finish its current receive
workers.shutdown();                                 // 2. no new tasks
if (!workers.awaitTermination(remaining, NANOSECONDS)) {
    workers.shutdownNow();                          // 3. interrupt stragglers
}
```

The order matters:

1. **Stop the poller and wait for it.** It may be in the middle of a `receive` that ignores interruption, such as a blocking HTTP call. If it returns messages, the poller can still hand them to the workers. Closing the executor first would reject those tasks (`RejectedExecutionException`), and the received messages would stay hidden until their timeout.
2. **Stop accepting tasks** and let in-flight messages finish.
3. **Force-stop on the deadline.** Unfinished messages are not lost: they were never deleted, so they reappear after their visibility timeout.

All three steps share one deadline (`shutdownGracePeriod`, default 20 s). Kubernetes waits 30 s by default before sending `SIGKILL`, so the default leaves margin.

`compareAndSet` makes `onStop` safe to call twice, or without a previous `onStart`.

### 3.7 Health probes: `status`

The poller records every finished poll, and `status()` returns a `PollerStatus` snapshot for two MicroProfile Health checks in `infrastructure/health`:

```java
recordPoll(true);    // after a receive returns, even with no messages
recordPoll(false);   // after a receive throws
```

| Probe | Endpoint | Fails when | Why |
|---|---|---|---|
| Liveness (`queue01-poller`) | `/q/health/live` | The poller thread died, or it has not finished a poll within `app.worker.poller-stall-timeout` (default 5 min) | Only a restart fixes a dead or hung poller |
| Readiness (`queue01-consumer`) | `/q/health/ready` | The consumer is not running, or its latest receive failed | Gates rolling updates: a release with a wrong connection string or queue name never becomes ready, so the rollout stops before old pods are replaced |

The key decision: **receive errors never fail liveness.** If Azure is down, every replica fails at the same time, and restarting them does not bring Azure back; it only adds restart loops and cold starts. The poller already backs off and retries, so the outage shows up in readiness instead. This was verified by stopping Azurite: readiness went `DOWN`, liveness stayed `UP`, and both were `UP` again after Azurite came back.

The stall timeout must exceed the longest legitimate gap between polls: the slowest receive (the Azure SDK retries a failed call for about 30 s) or a full set of in-flight messages finishing (bounded by the REST and publish timeouts). Five minutes leaves a wide margin.

Before `onStart` and while draining on shutdown, liveness reports `UP`: there is nothing a restart would fix. Readiness reports `DOWN`.

The worker serves no HTTP API, so `quarkus.http.host-enabled=false` keeps the main HTTP server closed and the probes are served only on the management port (`quarkus.management.port`, default 9000).

## 4. Cases covered

Each case is verified in `AzureQueueConsumerTest` (20 tests) and `QueueConsumerHealthCheckTest`, with 100% instruction, line, branch and method coverage.

| Case | Behavior | Test |
|---|---|---|
| Normal message | Domain context built, use case called, message deleted | `processesMessageWithItsContextAndDeletesIt` |
| Log correlation | `messageId` in the MDC during processing | `processesMessageWithItsContextAndDeletesIt` |
| Worker threads | Messages run on named platform threads, never virtual threads | `processesMessagesOnPlatformThreads` |
| Log correlation on failure | `messageId` still in the MDC when the error is logged | `failureIsLoggedWithMessageIdInMdc` |
| Use case fails | Message kept for retry; its slot is released | `keepsMessageWhenProcessingFailsAndReleasesItsSlot` |
| Any delivery count | Always delegated to the use case, which owns the retry limit | `delegatesEveryDeliveryToTheUseCaseWhateverItsCount` |
| Unreadable message | Kept for retry; slot released; next message processed | `unreadableMessageIsLeftInQueueAndReleasesItsSlot` |
| Azure unavailable | Error logged, backoff, polling resumes | `keepsPollingAfterReceiveFailure` |
| Batch size above Azure's limit | Requests capped at 32 | `neverRequestsMoreThanAzureBatchLimit` |
| Pod partially busy | Requests only as many messages as free slots | `requestsOnlyAsManyMessagesAsFreeSlots` |
| Shutdown with work in flight | Waits for it to finish | `stopWaitsForInFlightMessages` |
| Shutdown during a receive | Messages returned by that receive are still processed | `stopDispatchesMessagesReturnedByAnInFlightReceive` |
| Work outlives the grace period | Forced stop; message not deleted, so it is redelivered | `stopAbandonsMessagesThatOutliveGracePeriod` |
| Shutdown during backoff | Poller wakes up and exits | `stopEndsPollerDuringReceiveBackoff` |
| Shutdown thread interrupted | Forced stop; interrupt flag restored | `stopForcesShutdownWhenCallingThreadIsInterrupted` |
| Stop twice or without start | No-op | `stopWithoutStartIsNoOp` |
| Status before start and after stop | Not running | `statusBeforeStartIsNotRunning`, `statusAfterStopIsNotRunning` |
| Status after a poll | Running, poller alive, recent poll, receive succeeded | `statusReportsSuccessfulPoll` |
| Status after a failed receive | Poller alive, receive failed | `statusReportsFailedReceiveAsAPollThatDidNotReachTheQueue` |
| Poller thread dies | Reported as not alive | `statusReportsDeadPoller` |
| Liveness and readiness rules | Each combination of the table in 3.7 | `QueueConsumerHealthCheckTest` |

## 5. Advantages

- **Correct under multiple replicas with zero coordination.** The visibility timeout and `dequeueCount` do the coordination; replicas share no state.
- **No message is lost because of a crash.** Deleting only after success means a crash, an OOM kill or a forced shutdown leads to redelivery, not loss.
- **Bounded memory and CPU.** At most `concurrency` messages are in flight per pod, and the poller never holds messages it cannot process. With 64 KB maximum per message, the payloads in memory are negligible within 1.5 GiB.
- **Backpressure built in.** When the pod is saturated, it stops receiving. Other replicas take the load.
- **Plain blocking code.** The use case, the REST client and the publisher are simple sequential Java, without callbacks, `Mono` or `Uni`. A bounded thread pool is enough for the concurrency an I/O-bound pod with 2 CPUs needs.
- **Reliable log correlation.** One message runs on one thread, so the MDC needs no propagation.
- **Clean architecture boundary.** The consumer is the only class that knows Azure messages. The use case receives a domain record and signals the result with an exception. Moving to Kafka means writing another adapter, not touching the use case.
- **Testable.** The consumer can be driven directly (`onStart`/`onStop`) with mocks, including concurrency and shutdown races.

## 6. Disadvantages and limits

These are deliberate trade-offs or known gaps. Each one lists what would change it.

| Limit | Impact | How to address it |
|---|---|---|
| **Polling latency** | A message that arrives while the queue is empty waits up to `emptyQueueBackoff` (2 s). | Lower the backoff (more Azure calls) or use exponential backoff (see next row). |
| **Polling cost** | Azure bills per operation. An idle pod makes about 43,200 receive calls per day with a 2 s backoff, multiplied by the number of replicas. | Exponential backoff on empty receives, for example from 1 s up to 30 s, reset on the first message. |
| **Poison messages are diverted, without context** | After `maxDeliveryAttempts` (or at once, for an unparseable row) the use case stores the original text in `queue02` and the consumer deletes it from `queue01`. Nothing is lost, but `queue02` holds only the raw text: the reason is in the application log, not in the queue. | If the other flow needs it, wrap the text in an envelope (attempts, last error, timestamp). The earlier `queue01-poison` idea is superseded by `queue02`. |
| **Fixed visibility timeout** | If processing takes longer than `visibilityTimeout`, the message reappears while it is still being processed, and another replica processes it in parallel. | Keep `visibilityTimeout` above the REST timeouts plus the publish time (now 60 s against 12 s of REST timeouts). For long work, extend the visibility with `updateMessage` while processing. |
| **At-least-once, not exactly-once** | Duplicates are possible: a timeout as above, or a failed `delete` after a successful Kafka send, which sends the Kafka record twice. | Make downstream processing idempotent, for example by deduplicating on the original `messageId`. A queue cannot provide exactly-once on its own. |
| **No ordering** | Messages are processed in parallel and retries come back later. | Azure Storage Queue does not guarantee order anyway. If order matters, use Service Bus sessions or Kafka partitions. |
| **Immediate retries** | A failed message is retried as soon as its visibility timeout expires. There is no growing delay between attempts. | On failure, call `updateMessage` with a visibility timeout that grows with `dequeueCount`. |
| **One poller per queue** | A single receive call per cycle limits the throughput of one pod to roughly 32 messages per round trip. | Enough for this workload. For more throughput, scale replicas (for example with KEDA on queue length) before adding pollers. |
| **No rate limit** | Throughput is `concurrency / W`. If the downstream API gets faster, the worker sends more requests per second and can exceed the API's rate limit; `429` responses then cost a 60 s wait each and, after `maxDeliveryAttempts`, lose the message. | Add a per-pod token bucket set to `target_rate / maxReplicaCount`, and handle `429` with `Retry-After`. See [capacity-planning.md, section 7](capacity-planning.md#74-concurrency-is-not-a-rate-limit). |
| **One platform thread per in-flight message** | Each worker reserves a thread stack (about 1 MiB of address space, committed only as used). Fine at the default of 16 and up to a few hundred, but `concurrency` cannot grow to thousands. | Scale with replicas first. On Java 24 or later, virtual threads would lift this limit (see section 7). |

## 7. Alternatives considered

| Alternative | Why it was not chosen |
|---|---|
| **Apache Camel (`camel-quarkus-azure-storage-queue`)** | Excluded by a project requirement. It also hides the receive and delete semantics this proof of concept wants to make explicit. |
| **SmallRye Reactive Messaging** | The idiomatic Quarkus way for Kafka or AMQP, but it has no official Azure Storage Queue connector. Writing a custom connector is more work than this consumer, for no gain. |
| **`@Scheduled` polling (quarkus-scheduler)** | The poll rate is tied to a timer instead of the free capacity. Overlapping runs need extra care, and graceful drain on shutdown is harder. It does not reserve slots before receiving. |
| **Async SDK (`QueueAsyncClient`) with Reactor** | Non-blocking and efficient, but it mixes Reactor with Quarkus's Mutiny. Each step may run on a different thread, so the MDC needs explicit propagation, and the code is harder to read and test. Blocking code on a bounded thread pool gives enough throughput for this I/O-bound load with plain code. |
| **Virtual threads** | The deployment runs on Java 21. There, a virtual thread that blocks inside a `synchronized` block, or in a native call, pins its carrier thread. With 2 CPUs there are only 2 carriers, so two pinned threads in any library (Azure SDK, REST client, logging) would stall the whole pod. JEP 491 removes the `synchronized` case only from Java 24. On Java 24 or later, switching back means changing one line in `onStart`, to `Executors.newThreadPerTaskExecutor(Thread.ofVirtual()...)`. |
| **Azure Functions or KEDA-only scaling** | These are platform choices, not consumer designs. Functions is a different runtime. KEDA complements this consumer by scaling replicas on queue length. |
