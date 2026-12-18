# Capacity planning and autoscaling

> Spanish version: [capacity-planning.es.md](capacity-planning.es.md)

How to estimate the resources and number of replicas this worker needs, and how to configure autoscaling on the queue backlog.

The method in one sentence: **measure one pod, compute its throughput with Little's law, derive replicas from the arrival rate or the backlog you must drain, and let KEDA scale on queue length within limits set by Azure and the downstream API.**

> Azure Storage Queue is a **queue**, not a **topic**. Every message is processed by exactly one consumer, and any number of replicas can compete for the same queue. In a Kafka topic, by contrast, parallelism is capped by the number of partitions. The formulas here are for queues; Kafka needs partition-based sizing.

## 1. Why this workload scales on concurrency, not CPU

Each message spends almost all its time **waiting**: on the greeting REST API, on the publish to `queue02`, and on the delete in `queue01`. The CPU work per message (JSON, TLS, logging) is a few milliseconds.

Two consequences drive everything below:

- **More CPU does not make a message faster.** Waiting on a REST call costs no CPU. Throughput grows by processing **more messages at the same time** (`worker.concurrency`), not by giving the pod more cores.
- **Autoscaling on CPU is the wrong signal.** The backlog can grow to millions of messages while CPU stays at 20%, because the pod is busy waiting. Scale on **queue length** instead.

## 2. The throughput of one pod

### 2.1 Little's law

For a system in steady state, the number of items in progress equals the arrival rate multiplied by the time each item spends inside:

```
L = λ × W
```

Applied to one pod, with `L = worker.concurrency` messages in flight at all times:

```
C_pod = concurrency / W          (messages per second)
```

- `W`: average end-to-end processing time of one message (REST call + publish + delete), measured under load.
- `C_pod`: maximum throughput of one pod, as long as nothing else saturates first.

### 2.2 What else can saturate first

`C_pod = concurrency / W` holds only while all of these stay below their limits:

| Resource | Check | Typical limit |
|---|---|---|
| CPU | `C_pod × t_cpu ≤ 0.7 × cores × 1000` | `t_cpu` = CPU milliseconds per message. Keep 30% headroom for GC and spikes. |
| Downstream REST API | `C_pod × replicas ≤ API capacity` | Rate limits, connection pool size, its own latency growing under load |
| Azure queue | Total messages per second across all replicas | 2,000 msg/s per queue, 20,000 msg/s per storage account (1 KiB messages) |
| Poller | One receive call returns at most 32 messages | About `32 / receive_latency`. With 30 ms per receive, roughly 1,000 msg/s per pod, far above `C_pod` here |
| Visibility timeout | `W_p99 < worker.visibility-timeout` | If `W` grows under load, messages reappear while still in progress and are processed twice |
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
- Counters for processed, failed and discarded (poison) messages.
- A gauge for in-flight messages (`concurrency - permits.availablePermits()`).

Also watch the pod's CPU and memory usage (from Kubernetes metrics) and the queue length (from Azure Monitor or KEDA).

### 3.2 Load test procedure

Run it against a **real Azure Storage account**, not Azurite. Azurite is fine for functional tests, but its latency says nothing about production.

1. Deploy **one** replica with production-like resources and the real downstream API, or a stub with realistic latency.
2. Preload a backlog large enough to run for several minutes, for example 50,000 messages. One `az` call per message is too slow for this; send them in parallel with `curl` and a SAS token, as [load-testing.md](load-testing.md#33-load-the-backlog) shows.
3. Start with `worker.concurrency=16` and measure steady throughput (`C_pod`), `W` (p50, p99), CPU and memory.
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

- `queue_limit`: 2,000 msg/s for one queue. Every message also costs a delete on `queue01` and a put on `queue02`; both queues share the storage account limit of 20,000 msg/s.
- `api_limit`: how many requests per second the greeting API accepts.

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
      terminationGracePeriodSeconds: 30     # must exceed worker.shutdown-grace-period (20 s)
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

When KEDA scales down, Kubernetes sends `SIGTERM`. The consumer stops polling, finishes in-flight messages within `worker.shutdown-grace-period`, and exits. Anything left unfinished is redelivered by Azure after its visibility timeout, so scaling down never loses messages. Keep `terminationGracePeriodSeconds` above the grace period, or Kubernetes kills the pod mid-drain.

### 6.4 Scale to zero

`minReplicaCount: 0` removes all pods when the queue is empty. It saves the idle polling cost (about 43,200 receive calls per pod per day with the default 2 s backoff) and the reserved resources. The trade-off is latency: the first message waits for KEDA's next check plus a pod start, typically 30 to 90 seconds. Use it only if that delay is acceptable.

## 7. Checklist

1. Add processing-time, counter and in-flight metrics.
2. Load test one pod against real Azure: find the best `worker.concurrency`, then record `W`, `t_cpu` and `C_pod`.
3. Set `visibility-timeout` to 2 or 3 times `W_p99`.
4. Validate the pod size: CPU at most 70% at peak, memory well under the limit. Set `MaxRAMPercentage` and `ActiveProcessorCount`.
5. `minReplicaCount`: enough for normal bursts (section 4.2), at least 2 for availability.
6. `maxReplicaCount`: `floor(min(queue limit, API limit) / C_pod)` (section 4.3).
7. KEDA `queueLength` = `C_pod × T_target`, not the default 5.
8. `terminationGracePeriodSeconds` above `worker.shutdown-grace-period`.
9. Liveness and readiness probes on the management port (9000).
10. Re-measure whenever the downstream latency, the message size or the pod size changes.

## References

- [Scalability and performance targets for Queue Storage](https://learn.microsoft.com/en-us/azure/storage/queues/scalability-targets)
- [Performance and scalability checklist for Queue Storage](https://learn.microsoft.com/en-us/azure/storage/queues/storage-performance-checklist)
- [KEDA Azure Storage Queue scaler](https://keda.sh/docs/latest/scalers/azure-storage-queue/)
