# The mock-queue profile: run the flow without Azure Storage Queue

> Spanish version: [mock-queue.es.md](mock-queue.es.md)

The `mock-queue` profile replaces both queues with an HTTP endpoint. You send the message content with a `POST`, the worker runs the normal flow (API Procesor, Kafka mock) and the response is what would have been published to `queue02`. Nothing connects to Azure, so you need neither Azurite nor a storage account.

## 1. What changes

| Piece                                                       | Default             | With `mock-queue`                                                  |
| ----------------------------------------------------------- | ------------------- | ------------------------------------------------------------------ |
| `AzureQueueConsumer` (polls `queue01`)                      | On                  | Not built                                                          |
| Health checks `queue01-poller` and `queue01-consumer`       | On                  | Not built (only `api-procesor-token` remains)                      |
| `queue02` publisher                                         | `AzureQueueMessagePublisher` | `MockQueueMessagePublisher`: logs the payload and returns it to the caller |
| Main HTTP server                                            | Off                 | On, port `8090`, with `POST /mock-queue/queue01/messages`          |
| `ProcessMessageUseCase`, API Procesor client, Kafka mock    | Same                | Same                                                               |

The selection uses `@IfBuildProfile` and `@UnlessBuildProfile`, so it happens at **build** time. It works in `mvn quarkus:dev` and in a jar built with the profile. A jar built with the default `prod` profile does not contain the endpoint, and starting it with `-Dquarkus.profile=mock-queue` does not add it back.

The port is `8090`, not `8080`, because Docker Desktop and WSL often hold `8080` on Windows.

## 2. Start it

`mock-queue` only replaces the queues. It is combined with `local`, which brings the WireMock stubs for API Procesor and the auth server. The [Maven local profile](../README.md#maven-local-profile) already sets `quarkus.profile=local,mock-queue`, so enabling it is enough.

Git Bash:

```shell
ENABLE_MAVEN_LOCAL_PROFILE=true mvn quarkus:dev
```

cmd (no space before `&&`):

```shell
set ENABLE_MAVEN_LOCAL_PROFILE=true&& mvn quarkus:dev
```

PowerShell:

```shell
$env:ENABLE_MAVEN_LOCAL_PROFILE='true'; mvn quarkus:dev
```

Without the Maven profile, select both Quarkus profiles by hand. PowerShell needs the `-D` argument in quotes, or Maven fails:

```shell
mvn quarkus:dev -Dquarkus.profile=local,mock-queue
```

```shell
mvn quarkus:dev '-Dquarkus.profile=local,mock-queue'
```

The log shows `Profiles mock-queue,local activated` and `Listening on: http://localhost:8090`. To run against Azurite instead, override the profile with `-Dquarkus.profile=local` ([local-azurite.md](local-azurite.md)).

## 3. Send a message

The request body is the message content, exactly what you would put in `queue01`. Optional inputs:

| Input              | Where        | Default                     | Meaning                                                |
| ------------------ | ------------ | --------------------------- | ------------------------------------------------------ |
| `X-Message-Id`     | Header       | A new UUID                  | Message id; API Procesor receives it as `processId`    |
| `X-Correlation-Id` | Header       | The message id              | Correlation id, as the Azure consumer does             |
| `attempt`          | Query param  | `1`                         | Delivery attempt, sent to API Procesor                 |

Git Bash:

```shell
curl -i -X POST "http://localhost:8090/mock-queue/queue01/messages?attempt=1" -H 'Content-Type: application/json' -H 'X-Correlation-Id: my-correlation' -d '{"name":"world"}'
```

cmd:

```shell
curl -i -X POST "http://localhost:8090/mock-queue/queue01/messages?attempt=1" -H "Content-Type: application/json" -H "X-Correlation-Id: my-correlation" -d "{\"name\":\"world\"}"
```

Response:

```
HTTP/1.1 200 OK
X-Correlation-Id: my-correlation
X-Message-Id: b8f7470f-b774-49e0-933b-318c389ec37e

{"processId":"b8f7470f-b774-49e0-933b-318c389ec37e","status":"PROCESSED","message":"hello world"}
```

| Status | When                                                   | Body                                   |
| ------ | ------------------------------------------------------ | -------------------------------------- |
| `200`  | The flow finished                                      | The payload that would go to `queue02` |
| `400`  | Empty body or `attempt` below 1                        | `{"messageId":null,"error":"..."}`     |
| `500`  | The flow failed (API Procesor, auth server, Kafka...)  | `{"messageId":"...","error":"..."}`    |

The log lines carry `messageId` and `correlationId` in the MDC, as with a queued message:

```
[messageId=b8f7470f-...] [mock] Message received on queue01 (attempt 1)
[messageId=b8f7470f-...] [mock] Kafka record sent to topic processed-records, key my-correlation: {...}
[messageId=b8f7470f-...] [mock] Message published to queue02: {...}
```

## 4. Differences from the real queue

- **No redelivery.** A failure is returned as `500`. Send the message again, with a higher `attempt` if you want to imitate a retry.
- **No concurrency cap.** Each request runs on a Quarkus worker thread, outside the `worker.concurrency` semaphore. Use the real consumer for load tests ([load-testing.md](load-testing.md)).
- **Synchronous.** The response waits for the whole flow, so its time is the flow's time.
- **Unique message ids.** The response is matched to the published payload by message id. Two concurrent requests with the same `X-Message-Id` can get each other's result.
