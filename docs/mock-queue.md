# The mock-queue profile: run the flow without Azure Storage Queue

> Spanish version: [mock-queue.es.md](mock-queue.es.md)

The `mock-queue` profile replaces both queues with an HTTP endpoint. You send the message content with a `POST`, the worker runs the normal flow (API Procesor, Kafka mock) and the response is the outcome: the Kafka event, or the reason the message was diverted to `queue02`. Nothing connects to Azure, so you need neither Azurite nor a storage account.

## 1. What changes

| Piece                                                       | Default             | With `mock-queue`                                                  |
| ----------------------------------------------------------- | ------------------- | ------------------------------------------------------------------ |
| `AzureQueueConsumer` (polls `queue01`)                      | On                  | Not built                                                          |
| Health checks `queue01-poller` and `queue01-consumer`       | On                  | Not built (only `api-procesor-token` remains)                      |
| `queue02` (failed-message) publisher                        | `AzureQueueFailedMessagePublisher` | `MockQueueFailedMessagePublisher`: logs only the length of the original text, stores nothing |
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

The request body is the message content, exactly what you would put in `queue01`: one row of fields separated by `|`. The first three are `customerId`, `documentNumber` and `cardNumber`; extra trailing fields are ignored. Optional inputs:

| Input              | Where        | Default                     | Meaning                                                |
| ------------------ | ------------ | --------------------------- | ------------------------------------------------------ |
| `X-Message-Id`     | Header       | A new UUID                  | Message id; API Procesor receives it as `processId`    |
| `X-Correlation-Id` | Header       | The message id              | Correlation id, as the Azure consumer does             |
| `attempt`          | Query param  | `1`                         | Delivery attempt, sent to API Procesor                 |

Git Bash:

```shell
curl -i -X POST "http://localhost:8090/mock-queue/queue01/messages?attempt=1" -H 'Content-Type: text/plain' -H 'X-Correlation-Id: my-correlation' -d 'CUST-001|12345678|4111111111111111'
```

cmd:

```shell
curl -i -X POST "http://localhost:8090/mock-queue/queue01/messages?attempt=1" -H "Content-Type: text/plain" -H "X-Correlation-Id: my-correlation" -d "CUST-001|12345678|4111111111111111"
```

Response:

```
HTTP/1.1 200 OK
X-Correlation-Id: my-correlation
X-Message-Id: b8f7470f-b774-49e0-933b-318c389ec37e

{"status":"PROCESSED","event":{"processId":"b8f7470f-b774-49e0-933b-318c389ec37e","status":"PROCESSED","message":"hello world","customerId":"CUST-001","encryptedDocumentNumber":"v1:...","encryptedCardNumber":"v1:...","enqueuedAt":"..."},"reason":null}
```

The encrypted fields change on every call (random IV). A row that cannot be processed returns `200` too, with `DIVERTED` and the reason: the original text would have gone to `queue02`.

```shell
# Git Bash: a row with only two fields
curl -s -X POST "http://localhost:8090/mock-queue/queue01/messages" -H 'Content-Type: text/plain' -d 'CUST-001|12345678'
```

```shell
:: cmd
curl -s -X POST "http://localhost:8090/mock-queue/queue01/messages" -H "Content-Type: text/plain" -d "CUST-001|12345678"
```

```
{"status":"DIVERTED","event":null,"reason":"invalid message: expected at least 3 fields separated by '|', found 2"}
```

`attempt` above `app.worker.max-delivery-attempts` (default 5) also diverts the message without processing it, for example `?attempt=6`.

| Status | When                                                   | Body                                   |
| ------ | ------------------------------------------------------ | -------------------------------------- |
| `200`  | The flow finished, or the message was diverted         | `{"status":"PROCESSED\|DIVERTED","event":...,"reason":...}` |
| `400`  | Empty body or `attempt` below 1                        | `{"messageId":null,"error":"..."}`     |
| `500`  | A failure the real queue would redeliver (API Procesor, auth server, Kafka...) before the last attempt | `{"messageId":"...","error":"..."}` |

The log lines carry `messageId` and `correlationId` in the MDC, as with a queued message:

```
[messageId=b8f7470f-...] [mock] Message received on queue01 (attempt 1)
[messageId=b8f7470f-...] [mock] Kafka record sent to topic processed-records, key my-correlation: {...}
[messageId=b8f7470f-...] Message processed with status PROCESSED and sent to Kafka
```

## 4. Differences from the real queue

- **No redelivery.** A failure that the queue would redeliver is returned as `500`. Send the message again, with a higher `attempt` if you want to imitate a retry; on the last attempt (`attempt` equal to `app.worker.max-delivery-attempts`) the message is diverted instead.
- **No concurrency cap.** Each request runs on a Quarkus worker thread, outside the `app.worker.concurrency` semaphore. Use the real consumer for load tests ([load-testing.md](load-testing.md)).
- **Synchronous.** The response waits for the whole flow, so its time is the flow's time.
- **Nothing is stored in `queue02`.** The diverted original text is not kept anywhere: the log shows only its length, because the text may hold sensitive data. Use Azurite ([local-azurite.md](local-azurite.md)) to see what lands in `queue02`.
