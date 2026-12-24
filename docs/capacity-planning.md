# Capacity planning and autoscaling

> Spanish version: [capacity-planning.es.md](capacity-planning.es.md)

How to estimate the resources and number of replicas this worker needs, and how to configure autoscaling on the queue backlog.

The method in one sentence: **measure one pod, compute its throughput with Little's law, derive replicas from the arrival rate or the backlog you must drain, and let KEDA scale on queue length within limits set by Azure and the downstream API.**

> Azure Storage Queue is a **queue**, not a **topic**. Every message is processed by exactly one consumer, and any number of replicas can compete for the same queue. In a Kafka topic, by contrast, parallelism is capped by the number of partitions. The formulas here are for queues; Kafka needs partition-based sizing.

## 1. Why this workload scales on concurrency, not CPU

Each message spends almost all its time **waiting**: on API Procesor, on the Kafka send, and on the delete in `queue01`. A publish to `queue02` happens only for failed messages. The CPU work per message (JSON, TLS, logging) is a few milliseconds.

Two consequences drive everything below:

- **More CPU does not make a message faster.** Waiting on a REST call costs no CPU. Throughput grows by processing **more messages at the same time** (`app.worker.concurrency`), not by giving the pod more cores.
- **Autoscaling on CPU is the wrong signal.** The backlog can grow to millions of messages while CPU stays at 20%, because the pod is busy waiting. Scale on **queue length** instead.

## 2. The throughput of one pod

### 2.1 Little's law

For a system in steady state, the number of items in progress equals the arrival rate multiplied by the time each item spends inside:

```
L = λ × W
```

Applied to one pod, with `L = app.worker.concurrency` messages in flight at all times:

```
C_pod = concurrency / W          (messages per second)
```

- `W`: average end-to-end processing time of one message (REST call + Kafka send + delete), measured under load.
- `C_pod`: maximum throughput of one pod, as long as nothing else saturates first.

### 2.2 What else can saturate first

`C_pod = concurrency / W` holds only while all of these stay below their limits:

| Resource | Check | Typical limit |
|---|---|---|
| CPU | `C_pod × t_cpu ≤ 0.7 × cores × 1000` | `t_cpu` = CPU milliseconds per message. Keep 30% headroom for GC and spikes. |
| Downstream REST API | `C_pod × replicas ≤ API capacity` | Rate limits, connection pool size, its own latency growing under load |
| Azure queue | Total messages per second across all replicas | 2,000 msg/s per queue, 20,000 msg/s per storage account (1 KiB messages) |
| Poller | One receive call returns at most 32 messages | About `32 / receive_latency`. With 30 ms per receive, roughly 1,000 msg/s per pod, far above `C_pod` here |
| Visibility timeout | `W_p99 < app.worker.visibility-timeout` | If `W` grows under load, messages reappear while still in progress and are processed twice |
| Worker threads | One platform thread per unit of `concurrency` | Fine up to a few hundred threads in 1.5 GiB. Beyond that, add replicas instead (virtual threads are not used on Java 21) |

### 2.3 Worked example

The numbers below are **assumptions for illustration**. Replace them with measurements (section 3).

| Input | Value |
|---|---|
| REST call latency | 100 ms |
| Publish to `queue02` | 20 ms |
| Delete from `queue01` | 20 ms |
| Other overhead | 10 ms |
| **W** | **150 ms** |
| **t_cpu** | **5 ms of CPU per message** |
| Pod | 2 CPUs |

Note: the `queue02` publish in this table predates the failed-message flow. `queue02` now receives only failed messages, so on the success path that 20 ms is replaced by the Kafka send (a mock today, a broker acknowledgment later). The numbers are left as an illustration.

| `concurrency` | `C_pod` = concurrency / 0.150 s | CPU used = C_pod × 5 ms | CPU utilization on 2 cores |
|---|---|---|---|
| 16 (default) | 107 msg/s | 0.53 cores | 27% |
| 32 | 213 msg/s | 1.07 cores | 53% |
| 48 | 320 msg/s | 1.60 cores | 80% (above the 70% target) |

Reading the table: with the default `concurrency=16`, the 2 CPUs are mostly idle. Raising `concurrency` to 32 doubles throughput **with the same pod size**. In this example, raising it further would saturate the CPU before the queue, so 32 is the right value for a 2-CPU pod.

Rule of thumb: **raise concurrency until CPU reaches about 70%, `W` starts to grow, or the downstream API pushes back. Only then add replicas.**

## 3. Measure before you size

Estimates are a starting point. Real values for `W` and `t_cpu` come from a load test.

### 3.1 Metrics the worker needs

The worker does not publish metrics yet. Before load testing, add `quarkus-micrometer-registry-prometheus` and record:

- A timer for the processing time of each message (`W`, with p50, p95 and p99).
- Counters for processed, failed and diverted (to `queue02`) messages.
- A gauge for in-flight messages (`concurrency - permits.availablePermits()`).

Also watch the pod's CPU and memory usage (from Kubernetes metrics) and the queue length (from Azure Monitor or KEDA).

### 3.2 Load test procedure

Run it against a **real Azure Storage account**, not Azurite. Azurite is fine for functional tests, but its latency says nothing about production.

1. Deploy **one** replica with production-like resources and the real downstream API, or a stub with realistic latency.
2. Preload a backlog large enough to run for several minutes, for example 50,000 messages. One `az` call per message is too slow for this; send them in parallel with `curl` and a SAS token, as [load-testing.md](load-testing.md#33-load-the-backlog) shows.
3. Start with `app.worker.concurrency=16` and measure steady throughput (`C_pod`), `W` (p50, p99), CPU and memory.
4. Repeat with 32, 48, 64... Stop when the first of these happens: CPU above 70%, `W` p99 growing by more than about 20%, or errors from the downstream API.
5. Keep the last good value. That is your `concurrency` and your measured `C_pod`.
6. Derive `t_cpu = CPU cores used / C_pod`. Check that `visibility-timeout` stays well above `W_p99` (2 to 3 times is a sane margin).

## 4. How many replicas

Two different questions need two different formulas.

### 4.1 Steady load: messages keep arriving at a rate λ

Size for the arrival rate with headroom (target 70% utilization so bursts do not build a backlog):

```
replicas = ceil( λ / (0.7 × C_pod) )
```

Example: 300 msg/s arriving and `C_pod = 213` gives `ceil(300 / 149) = 3` replicas.

If `λ` is higher than what one pod can handle **and** you keep adding replicas, check the global ceiling from section 4.3.

### 4.2 Burst: a backlog of N messages must be drained within T seconds

```
replicas = ceil( N / (T × C_pod) )
```

For **1,000 messages** with `C_pod = 213 msg/s` (concurrency 32):

| Drain target T | Replicas | Real drain time |
|---|---|---|
| 10 s | `ceil(1000 / 2130)` = 1 | about 4.7 s |
| 2 s | `ceil(1000 / 426)` = 3 | about 1.6 s |

**1,000 messages is a small backlog** for this worker. One well-tuned pod drains it in about 5 seconds. Adding pods for it is pointless, and so is autoscaling, because of the reaction time below.

### 4.3 Upper bound: replicas that can actually help

Beyond a point, more replicas only add cost and pressure on shared limits:

```
max_replicas = floor( min(queue_limit, api_limit) / C_pod )
```

- `queue_limit`: the messages per second one queue can move. Azure's target is 2,000 per second per queue, but count it in **operations**: every put, receive and delete is a request to the same queue. On `queue01` each message costs about 2 operations (put + delete + 1/32 of a receive) when it is loaded and consumed at the same time, so the usable rate is about **1,000 msg/s**; if the queue is loaded first, about 1,000 to 1,900 msg/s while draining. Section 7 works through it.
- The storage account accepts about 20,000 requests per second across all its queues, including the puts on `queue02` (now only for failed messages).
- `api_limit`: how many requests per second API Procesor accepts.

Example: with `C_pod = 213` and an API that accepts 1,000 req/s, `floor(1000 / 213) = 4`. A fifth replica would only produce errors and retries.

### 4.4 Autoscaling reaction time

A new replica does not help immediately:

| Step | Typical time |
|---|---|
| KEDA polls the queue length (`pollingInterval`) | up to 30 s (default) |
| HPA computes and applies the new replica count | a few seconds |
| Pod scheduling and image pull | 5 to 60 s (much less if the image is cached on the node) |
| JVM start (Quarkus) | 1 to 3 s |
| **Total** | **roughly 30 to 90 s** |

So a burst that one pod drains in less than about a minute is over before new replicas arrive. **Size `minReplicaCount` for your normal bursts, and use autoscaling for sustained growth.**

## 5. Pod resources

The project sets **2 CPUs and 1.5 GiB** per pod. Here is how to apply and validate that sizing.

### 5.1 Kubernetes requests and limits

```yaml
resources:
  requests:
    cpu: "2"
    memory: 1536Mi
  limits:
    memory: 1536Mi        # memory limit = request: predictable, no overcommit
    # no CPU limit: avoids CFS throttling that adds latency spikes
```

- **Memory: limit equal to request.** Exceeding it kills the pod (OOMKilled), so the scheduler must reserve exactly what the pod may use.
- **CPU: request only, no limit** is common practice for latency-sensitive services. A CPU limit throttles the pod in 100 ms periods even when the node has idle cores. If your platform requires CPU limits, set the limit equal to the request.

### 5.2 JVM settings that must match the container

```
JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:ActiveProcessorCount=2"
```

- **`MaxRAMPercentage=75`**: the JVM's default heap is only 25% of the container memory, which would be about 384 MiB out of 1.5 GiB. 75% leaves room for metaspace, thread stacks, direct buffers and the JDK HTTP client. Some base images, such as the Red Hat OpenJDK images used by Quarkus, already set their own percentage; check `-XX:+PrintFlagsFinal` once.
- **`ActiveProcessorCount=2`**: the JVM sizes GC threads, the common pool and other internal pools from the CPU count it detects. With a CPU limit it reads the limit. **Without a CPU limit it can see all the node's cores**, for example 16, and oversize every pool. Pin it to the request.

### 5.3 Is 2 CPUs and 1.5 GiB the right size?

Measure, then decide:

- **CPU:** if the load test shows CPU well below 70% at the concurrency where `W` starts to grow, the pod is CPU-oversized. Two smaller pods (for example 1 CPU each) give the same throughput with better availability and finer scaling steps.
- **Memory:** the memory per in-flight message is tiny (messages are at most 64 KiB). Look at the pod's RSS under load. If it stays far below 1.5 GiB, lower the request; every replica reserves that memory on a node.
- **Bigger vs. more pods:** each JVM has a fixed baseline (heap, metaspace, threads, connection pools). Few large pods waste less on that baseline; many small pods scale more smoothly and survive node loss better. For an I/O-bound worker like this one, **several medium pods** are usually the better trade.

## 6. Autoscaling with KEDA

KEDA (Kubernetes Event-driven Autoscaling) reads the queue length and drives the HPA. Its `azure-queue` scaler computes:

```
desired_replicas = ceil( queue_length / queueLength )
```

where `queueLength` is the **target number of messages per replica**, not a threshold.

### 6.1 Choosing `queueLength`

The default is **5**. For this worker that is far too low: 1,000 messages would ask for 200 replicas.

Set it to the backlog one replica can drain within your acceptable delay:

```
queueLength = C_pod × T_target
```

Example: `C_pod = 213` and `T_target = 10 s` gives `queueLength ≈ 2000`. With 10,000 messages waiting, KEDA asks for `ceil(10000 / 2000) = 5` replicas, subject to `maxReplicaCount`.

`queueLengthStrategy: all` (the default) also counts the hidden, in-flight messages. That is what we want: while replicas are busy processing, the backlog is not considered gone, so KEDA does not scale down too early.

### 6.2 Example manifests

Connection string from a Kubernetes Secret (simplest). Prefer workload identity (`podIdentity.provider: azure-workload`) in production, so no key is stored in the cluster.

```yaml
apiVersion: v1
kind: Secret
metadata:
  name: queue01-storage
type: Opaque
stringData:
  connection: "<storage account connection string>"
---
apiVersion: keda.sh/v1alpha1
kind: TriggerAuthentication
metadata:
  name: queue01-auth
spec:
  secretTargetRef:
    - parameter: connection
      name: queue01-storage
      key: connection
---
apiVersion: keda.sh/v1alpha1
kind: ScaledObject
metadata:
  name: poc-azure-queue
spec:
  scaleTargetRef:
    name: poc-azure-queue            # the Deployment
  minReplicaCount: 2                 # covers normal bursts and survives losing one pod
  maxReplicaCount: 4                 # from section 4.3: floor(min(queue, API limit) / C_pod)
  pollingInterval: 15                # seconds between queue length checks (default 30)
  cooldownPeriod: 300                # only used when scaling to zero
  advanced:
    horizontalPodAutoscalerConfig:
      behavior:
        scaleDown:
          stabilizationWindowSeconds: 300   # avoid flapping after a burst
          policies:
            - type: Pods
              value: 1
              periodSeconds: 60             # remove at most one pod per minute
        scaleUp:
          stabilizationWindowSeconds: 0     # react immediately to growth
  triggers:
    - type: azure-queue
      metadata:
        queueName: queue01
        queueLength: "2000"          # C_pod × T_target, see 6.1
        queueLengthStrategy: all
      authenticationRef:
        name: queue01-auth
```

### 6.3 Deployment settings that work with scaling

```yaml
spec:
  template:
    spec:
      terminationGracePeriodSeconds: 30     # must exceed app.worker.shutdown-grace-period (20 s)
      containers:
        - name: poc-azure-queue
          ports:
            - name: management
              containerPort: 9000           # health probes only; the worker has no HTTP API
          livenessProbe:
            httpGet:
              path: /q/health/live
              port: management
            periodSeconds: 10
            failureThreshold: 3
          readinessProbe:
            httpGet:
              path: /q/health/ready
              port: management
            periodSeconds: 10
            failureThreshold: 3
```

Liveness restarts the pod only when the poller is dead or stalled, never because Azure is unreachable. Readiness turns `DOWN` while receives fail, which pauses a rolling update instead of replacing healthy pods with broken ones. See [the consumer design, section 3.7](azure-queue-consumer.md#37-health-probes-status).

When KEDA scales down, Kubernetes sends `SIGTERM`. The consumer stops polling, finishes in-flight messages within `app.worker.shutdown-grace-period`, and exits. Anything left unfinished is redelivered by Azure after its visibility timeout, so scaling down never loses messages. Keep `terminationGracePeriodSeconds` above the grace period, or Kubernetes kills the pod mid-drain.

### 6.4 Scale to zero

`minReplicaCount: 0` removes all pods when the queue is empty. It saves the idle polling cost (about 43,200 receive calls per pod per day with the default 2 s backoff) and the reserved resources. The trade-off is latency: the first message waits for KEDA's next check plus a pod start, typically 30 to 90 seconds. Use it only if that delay is acceptable.

## 7. Worked case: one million records, API limited to 1,000 req/s

The scenario: a job produces **1,000,000 records** and puts each one in `queue01`. The worker listens from the start, so it begins processing while the queue is still being filled. API Procesor accepts **1,000 requests per second**.

The goal is the shortest total time **without hitting any limit**. A hit limit does not just slow things down: it adds retries, waiting time and extra operations, so the total time becomes unpredictable and the job costs more processing than it needs.

### 7.1 The limits

| Limit | Value | Source |
|---|---|---|
| API Procesor | 1,000 req/s | Scenario |
| One queue | 2,000 messages/s (1 KiB) | Azure scalability targets |
| Storage account | 20,000 requests/s | Azure scalability targets |
| Message size | 64 KiB | Azure scalability targets |
| Batch send | Not available: one message, one request | Azure Queue REST API |
| Receive | Up to 32 messages per call | Azure Queue REST API |

Azure answers with `503 Server Busy` or `500 Operation Timeout` when a queue goes over its target, and recommends avoiding sudden spikes. API Procesor presumably answers with `429 Too Many Requests` above its limit.

### 7.2 The operation budget of `queue01`

Every message costs operations on `queue01`:

| Operation | Per message | Who |
|---|---|---|
| Put | 1 | Producer |
| Receive | 1/32 with a full queue, up to 1 when the queue is nearly empty | Worker |
| Delete | 1 | Worker |

With producer rate `P` and worker rate `C`, both in messages per second, and a target of **80% of 2,000** to stay clear of throttling:

```
P + C × (1 + 1/32) ≤ 1,600 operations/s
C ≤ 750 msg/s          (75% of the API limit, room for retries and other clients)
```

The queue, not the API, is the tighter limit when both sides run at the same time. Two more rules follow:

- **Keep `P` slightly above `C`.** Then the backlog grows slowly and every receive returns a full batch of 32. If the worker is faster than the producer, the queue stays almost empty: each receive returns one or two messages, the operations per message approach 3, and the budget above no longer holds.
- **Throttle the producer.** Without a cap, a loader with dozens of parallel senders easily goes past 2,000 puts per second on its own.

### 7.3 Three strategies

| Strategy | Producer | Worker | Total time | Risk |
|---|---|---|---|---|
| **Load first, then process** | 1,600 msg/s, workers at zero | 750 msg/s afterwards | about 10 min + 22 min = **32 min** | None, but the slowest |
| **Concurrent and balanced (recommended)** | 800 msg/s, capped | 750 msg/s, capped | about **22 min** | None while both caps hold |
| **Concurrent without caps** | As fast as possible | As fast as possible | Unpredictable | 503 from Azure, 429 from the API, retries, lost time |

The balanced numbers: the producer finishes after `1,000,000 / 800 = 1,250 s` (about 21 min). By then the worker has processed `750 × 1,250 = 937,500` messages, and the remaining 62,500 take another 83 s. `queue01` peaks at `800 + 750 × 1.03 ≈ 1,573` operations per second, below the 1,600 budget. The storage account adds the 750 puts per second on `queue02`, about 2,300 requests per second in total, far below 20,000. These numbers were computed when every message was published to `queue02`; it now receives only failed messages, so the real load is lower.

The balanced strategy already runs the worker at its API cap of 750 msg/s for the whole job, so its 22 minutes are the best possible at that margin. The theoretical floor is `1,000,000 / 1,000 = 16.7 min`, set by the API itself; section 7.7 covers how to get closer.

### 7.4 Concurrency is not a rate limit

Little's law gives the worker's rate as `C = concurrency / W`, and `W` depends on the API. With the stub's 200 to 800 ms:

| Total concurrency | `W` | Worker rate | API limit |
|---|---|---|---|
| 390 | 0.52 s (average) | 750 msg/s | Within |
| 390 | 0.30 s (API faster) | 1,300 msg/s | **Exceeded: 429** |
| 390 | 0.85 s (API slower) | 459 msg/s | Within, but slower than planned |

Sizing concurrency for the average `W` exceeds the limit as soon as the API speeds up, and misses the target when it slows down. The robust setup is:

- **Concurrency sized for the slow case:** `C × W_p99 ≈ 750 × 0.85 ≈ 640` messages in flight across all pods, so the target rate holds when the API slows down.
- **An explicit rate limiter in each pod** that caps the real rate, so a fast API cannot push it over: `rate_per_pod = target_rate / maxReplicaCount`.

**The worker has no rate limiter yet.** It is a required code change for this scenario: a token bucket in front of the use case, configured with something like `app.worker.max-messages-per-second`. Dividing by `maxReplicaCount` makes it safe by construction: if a pod dies, the others do not speed up, so the total can only drop below the limit, never exceed it.

### 7.5 Recommended configuration

| Setting | Value | Why |
|---|---|---|
| Producer rate | **800 msg/s**, with a rate limiter | Slightly above the worker so receives stay full (7.2). With puts of about 20 ms, 16 to 32 parallel senders are enough |
| Replicas | **4**, fixed for the job (`minReplicaCount` = `maxReplicaCount` = 4) | The platform allows at most 4. The per-pod rate is computed from this number |
| `WORKER_CONCURRENCY` | **160** | `4 × 160 = 640` in flight, enough for `W_p99 ≈ 0.85 s` (7.4). 160 platform threads per pod is well within the few hundred a pod handles |
| Rate limit per pod (new) | **187.5 msg/s** | `750 / 4`. A token bucket accepts fractional rates |
| `WORKER_BATCH_SIZE` | **32** | One receive per 32 messages with a full queue |
| `WORKER_VISIBILITY_TIMEOUT` | **60s** | Well above `W_p99` plus the REST timeouts (2 s + 10 s) |
| `quarkus.rest-client.api-procesor.connection-pool-size` | **160** or more | Set it explicitly to at least the concurrency, so no in-flight message waits for a free connection. The default is not sized for 128 parallel calls |
| Pod resources | **1 CPU, 1 GiB** to start | 187.5 msg/s × about 1 ms of CPU ≈ 0.19 cores ([load-testing.md](load-testing.md#6-results-measured-on-this-proof-of-concept)). Confirm in a pod |

Resulting totals: about 750 req/s to the API, about 1,573 operations/s on `queue01`, about 2,300 requests/s on the storage account. Every limit keeps a margin of 20% or more.

If one of the 4 pods is lost during the job, the other 3 keep their own cap: the total drops to `3 × 187.5 ≈ 562` msg/s and the job takes about 30 minutes instead of 22, but no limit is exceeded. That is the point of dividing by `maxReplicaCount`.

### 7.6 If a limit is hit anyway

Even with caps, a limit can be hit, for example if another client shares the API. What happens today:

| Event | Current behavior | Cost | Improvement |
|---|---|---|---|
| `503` from Azure | The SDK retries with exponential backoff | Seconds of delay per affected call | Caps from 7.5; spread queues over storage accounts if other workloads share one |
| `429` from the API | Counted as a failure. The message waits the full visibility timeout (60 s) and comes back with a higher `dequeueCount` | One more receive and delete, 60 s of delay. **After 5 attempts the message is diverted to `queue02`** | Handle `429` apart: make it visible again after the `Retry-After` delay with `updateMessage`, and raise `max-delivery-attempts` for this job |
| Nearly empty queue | Small receives | More operations per message | Keep the producer slightly ahead (7.2) |

The diversion rule is the dangerous one: with sustained `429` responses, valid records reach 5 attempts and are diverted to `queue02` instead of being processed (the text is kept, but another flow has to reprocess it). That is one more reason the rate limiter is required before running this job.

### 7.7 Getting closer to the 16.7-minute floor

Going faster means using more of the API: for example 90%, 900 msg/s, which finishes in about 18.5 minutes. Then the queue becomes the limit: `P + 900 × 1.03 ≤ 1,600` leaves only 673 puts per second for the producer, below the worker's rate, so the queue runs nearly empty and the receives stop being efficient (7.2). Two ways around it:

- **Group records in one message.** With 20 records per message (if they fit in 64 KiB), the job puts 50,000 messages instead of 1,000,000, and the queue stops being a limit. The trade-off: if one record fails, the whole group is retried, so processing must be idempotent, and the use case changes. **If the API accepts batches too**, its 1,000 req/s carries many more records per second, and this option becomes the big win.
- **Split into several queues** (`queue01-0` to `queue01-N`), each with its own 2,000 per second. It needs one consumer per queue and routing in the producer: more moving parts.

Either way the gain is about 3.5 minutes, paid with a smaller margin against `429`. For a job of this size, the balanced setup from 7.5 is the best trade-off. Grouping pays off when the API takes batches or the volume grows by an order of magnitude.

### 7.8 Validate before the real run

1. Run the job with **100,000 records** against the real storage account and API, with the configuration from 7.5.
2. Watch: messages per second on both sides, `W` p50 and p99, `503` and `429` counts (both should be zero), the length of `queue01` (it should grow slowly, not drop to zero), CPU and memory of the pods.
3. Adjust the producer rate and the per-pod rate if any count is not zero, then run the full million.

## 8. Checklist

1. Add processing-time, counter and in-flight metrics.
2. Load test one pod against real Azure: find the best `app.worker.concurrency`, then record `W`, `t_cpu` and `C_pod`.
3. Set `visibility-timeout` to 2 or 3 times `W_p99`.
4. Validate the pod size: CPU at most 70% at peak, memory well under the limit. Set `MaxRAMPercentage` and `ActiveProcessorCount`.
5. `minReplicaCount`: enough for normal bursts (section 4.2), at least 2 for availability.
6. `maxReplicaCount`: `floor(min(queue limit, API limit) / C_pod)` (section 4.3).
7. KEDA `queueLength` = `C_pod × T_target`, not the default 5.
8. `terminationGracePeriodSeconds` above `app.worker.shutdown-grace-period`.
9. Liveness and readiness probes on the management port (9000).
10. For a bulk job loaded while it is processed: cap the producer and add a per-pod rate limiter (section 7).
11. Re-measure whenever the downstream latency, the message size or the pod size changes.

## References

- [Scalability and performance targets for Queue Storage](https://learn.microsoft.com/en-us/azure/storage/queues/scalability-targets)
- [Performance and scalability checklist for Queue Storage](https://learn.microsoft.com/en-us/azure/storage/queues/storage-performance-checklist)
- [KEDA Azure Storage Queue scaler](https://keda.sh/docs/latest/scalers/azure-storage-queue/)
