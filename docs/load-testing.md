# Local load testing

[Versión en español](load-testing.es.md)

This guide fills `queue01` with thousands of messages at once and watches the worker drain them while the API Procesor stub answers with a random delay of 200 to 800 ms. It builds on the local setup in [local-azurite.md](local-azurite.md).

**What a local test can and cannot tell you.** It shows how the worker behaves under a backlog: steady throughput, retries, health probes, a clean shutdown with work in flight. It cannot measure the worker's real ceiling, because Azurite and the WireMock stub saturate first (see [section 6](#6-results-measured-on-this-proof-of-concept)). For sizing numbers, run the same procedure against a real Azure Storage account, as [capacity-planning.md](capacity-planning.md#32-load-test-procedure) describes.

## 1. What you need

Everything from [local-azurite.md](local-azurite.md): Node.js and Azurite in the `.azurite` folder, the Azure CLI, Maven and a JDK. The load itself is sent with `curl`, which ships with Windows 10 and later and with Git Bash. Nothing needs admin rights.

## 2. The `load` profile

The `load` Quarkus profile is combined with `local`: `-Dquarkus.profile=local,load`. It changes two things:

| Setting | Value | Why |
|---|---|---|
| `quarkus.wiremock.devservices.files-mapping` | `src/test/resources/wiremock-load` | Same API Procesor stub, but each response waits a random time between 200 and 800 ms (`delayDistribution` of type `uniform`) |
| `quarkus.log.category."pe.aravello".level` | `INFO` | `DEBUG` logs every message twice; at load test rates that is noise |

The stub mapping is `src/test/resources/wiremock-load/mappings/api-procesor-create-process.json`. Change `lower` and `upper` there to simulate a faster or slower API.

## 3. Run the test

The commands are shown for cmd and Git Bash. Both were validated on Windows.

### 3.1 Start Azurite in memory

```bat
.azurite\node_modules\.bin\azurite-queue --inMemoryPersistence --queuePort 10001 --skipApiVersionCheck
```

```bash
.azurite/node_modules/.bin/azurite-queue --inMemoryPersistence --queuePort 10001 --skipApiVersionCheck
```

Use `--inMemoryPersistence` for load tests. With disk persistence, Azurite crashed (segmentation fault) during a run of a few thousand messages. To reset, stop Azurite and start it again: in memory, everything is gone. Do not use `az storage message clear` on a large queue: with 16,000 messages it blocked Azurite for more than 5 minutes.

### 3.2 Create the queues and a SAS token

The load goes straight to the queue REST API with a SAS token, because one `az` call per message takes about a second.

cmd:

```bat
set AZURE_STORAGE_CONNECTION_STRING=DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;
az storage queue create -n queue01 --only-show-errors
az storage queue create -n queue02 --only-show-errors
for /f "delims=" %a in ('az storage queue generate-sas -n queue01 --permissions rap --expiry 2030-01-01 -o tsv --only-show-errors') do set SAS=%a
set Q=http://127.0.0.1:10001/devstoreaccount1/queue01
```

Git Bash:

```bash
export AZURE_STORAGE_CONNECTION_STRING="DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;"
az storage queue create -n queue01 --only-show-errors
az storage queue create -n queue02 --only-show-errors
SAS=$(az storage queue generate-sas -n queue01 --permissions rap --expiry 2030-01-01 -o tsv --only-show-errors | tr -d '\r')
Q=http://127.0.0.1:10001/devstoreaccount1/queue01
```

The SAS grants `r` (read the queue length), `a` (add messages) and `p` (process). `tr -d '\r'` strips the Windows line ending that `az` adds in Git Bash.

### 3.3 Load the backlog

Load the messages **before** starting the application, so the test starts with a full queue. Every message is the same valid row, `CUST-001|12345678|4111111111111111` (fields separated by `|`): a message that is not a row of at least three fields is diverted to `queue02` instead of going through the API Procesor stub, and the test would measure the wrong path. One `curl` process sends them in parallel: `[1-5000]` repeats the request 5,000 times through URL globbing, and `-Z` runs up to 50 at a time. The `n` query parameter only feeds the globbing; Azure ignores it.

cmd:

```bat
curl -s -Z --parallel-max 50 -X POST -d "<QueueMessage><MessageText>CUST-001|12345678|4111111111111111</MessageText></QueueMessage>" "%Q%/messages?%SAS%&n=[1-5000]" > NUL
curl -sI "%Q%?comp=metadata&%SAS%" | findstr /i approximate
```

Git Bash:

```bash
curl -s -Z --parallel-max 50 -X POST -d '<QueueMessage><MessageText>CUST-001|12345678|4111111111111111</MessageText></QueueMessage>' "$Q/messages?$SAS&n=[1-5000]" > /dev/null
curl -sI "$Q?comp=metadata&$SAS" | grep -i approximate
```

The second command prints `x-ms-approximate-messages-count: 5000`. Against Azurite in memory this loads about 2,600 messages per second (20,000 in 7.6 s).

**Keep the backlog at 5,000 messages or fewer.** Azurite slows down as the queue grows: with about 19,000 messages, each operation took 300 to 450 ms instead of 10 to 20 ms, and the test measured Azurite instead of the worker.

### 3.4 Start the application

cmd:

```bat
set WORKER_CONCURRENCY=16
mvn quarkus:dev -Dquarkus.profile=local,load
```

Git Bash:

```bash
WORKER_CONCURRENCY=16 mvn quarkus:dev -Dquarkus.profile=local,load
```

`-Dquarkus.profile=local,load` also works when the Maven `local` profile is active: the command-line value wins over the one the profile sets.

### 3.5 Watch it drain

Print the queue length every 10 seconds, from the terminal where `Q` and `SAS` are set.

cmd:

```bat
for /l %i in (1,1,30) do @(curl -sI "%Q%?comp=metadata&%SAS%" | findstr /i approximate & timeout /t 10 > NUL)
```

Git Bash:

```bash
for i in $(seq 30); do date +%T; curl -sI "$Q?comp=metadata&$SAS" | grep -i approximate; sleep 10; done
```

Throughput is the drop per interval divided by its length. The count includes messages that are being processed (they are hidden, not deleted), so ignore the first interval.

Also watch:

- **Health:** `curl localhost:9000/q/health` stays `UP`.
- **Errors:** `ERROR` lines in the application log. `Processing failed ... timeout period of 10000ms has been exceeded` means the REST calls are waiting for the stub (see section 5).
- **CPU and memory:** Task Manager, or JDK Mission Control (a portable ZIP) attached to the Quarkus process.
- **Graceful shutdown:** press `q` in the Quarkus terminal while the queue is still draining. The log shows `Stopping consumer, waiting for in-flight messages`, and nothing is lost: unfinished messages reappear after the visibility timeout.

## 4. What to expect

With the stub's average delay of 500 ms, each message takes `W ≈ 0.52 s` end to end. Little's law gives the throughput:

```
throughput = concurrency / W
16 / 0.52 s ≈ 31 msg/s
```

The test confirmed it: 30 msg/s with `WORKER_CONCURRENCY=16`. If you measure much less, something other than the worker is the bottleneck; section 6 lists the ones found.

## 5. Concurrency above 16

The WireMock Dev Service runs with WireMock's default of **25 request threads**, and each delayed response keeps its thread busy. The stub tops out at about `25 / 0.5 s = 50` requests per second, and the extension has no setting to change that. With `WORKER_CONCURRENCY=64`, REST calls queued in the stub until they hit the 10 s read timeout.

For higher concurrency, run WireMock standalone with asynchronous responses, which do not hold a thread during the delay. Download the JAR once into the git-ignored `.wiremock` folder (same command in cmd and Git Bash):

```shell
mvn dependency:copy -Dartifact=org.wiremock:wiremock-standalone:3.13.0 -DoutputDirectory=.wiremock
java -jar .wiremock/wiremock-standalone-3.13.0.jar --port 8089 --root-dir src/test/resources/wiremock-load --async-response-enabled true --async-response-threads 200 --container-threads 200 --disable-request-logging
```

Then start the application with the Dev Service turned off, so it uses this stub on the same port:

```shell
mvn quarkus:dev -Dquarkus.profile=local,load -Dquarkus.wiremock.devservices.enabled=false
```

The standalone stub answered 500 requests, 100 at a time, in 3 s.

## 6. Results measured on this proof of concept

One run on a Windows laptop: Azurite in memory, application in `quarkus:dev`, stub delay 200 to 800 ms.

| Stub | `concurrency` | Backlog | Throughput | Bottleneck |
|---|---|---|---|---|
| Dev Service | 16 | 3,000 | 30 msg/s | None: matches `16 / 0.52 s` |
| Dev Service | 16 | about 19,000 | 12 msg/s | Azurite: 300 to 450 ms per operation, its Node process at 100% of one core |
| Dev Service | 64 | 5,000 | about 38 msg/s, with REST timeouts | The stub: 25 threads |
| Standalone | 64 | 5,000 | 38 msg/s, no errors | Azurite: Node at 100% of one core, 230 to 560 ms per operation |

How to read it:

- **The worker behaves as designed** up to the point where its dependencies saturate: throughput follows Little's law, failures are retried, nothing is lost.
- **Locally, about 40 msg/s is the ceiling**, and it belongs to Azurite. Azurite is a single Node.js process, and every message costs it at least two operations: the receive and the delete. The ceiling was measured when each message also cost a publish to `queue02`; that put now happens only for failed messages, so the real ceiling may be somewhat higher.
- **The worker barely used CPU.** At 38 msg/s the application took about 4% of one core, so CPU work per message is around 1 ms. That supports the I/O-bound assumption in [capacity-planning.md](capacity-planning.md), but measure it again in a pod: dev mode is not production.

## 7. One million messages

At `W ≈ 0.52 s`, one pod needs a long time no matter where it runs:

| `concurrency` | Throughput per pod | 1,000,000 messages with 1 pod | With 4 pods |
|---|---|---|---|
| 16 | about 31 msg/s | about 9 h | about 2.3 h |
| 64 | about 123 msg/s | about 2.3 h | about 34 min |

Azurite cannot get there: it slows down past a few thousand messages and processes about 40 messages per second at best. Run that test against a real storage account (one queue accepts up to 2,000 messages per second) with several replicas and KEDA, as [capacity-planning.md](capacity-planning.md) describes. The same `curl` loader works there with a SAS token for the real queue over `https`.

## 8. Clean up

- Stop the application (`q` in its terminal) and the standalone WireMock, if you used it (`Ctrl+C`).
- Stop Azurite. In memory, that deletes all queues and messages.
- Make sure ports 8089, 9000 and 10001 are free before the next run. On Windows a `quarkus:dev` stopped from an IDE or a background task can leave its `java.exe` running.
