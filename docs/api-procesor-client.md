# The API Procesor client: generated code, headers and Bearer token

> Spanish version: [api-procesor-client.es.md](api-procesor-client.es.md)

For every message, the use case parses the row into a record (customer id, document number, card number), calls API Procesor (`POST`, Bearer token) with it, and sends the result to Kafka (a mock for now) with the sensitive fields encrypted. A message that cannot be processed goes to `queue02`. This document explains how the REST client is generated, where each header comes from, how the Bearer token is shared by all worker threads, and how to try the flow locally.

## 1. Generating the client

The client is not written by hand. It is generated at build time from the OpenAPI contract `src/main/resources/openapi/api-procesor-v1.yaml`:

| Piece            | Value                                                                                                                                         |
| ---------------- | --------------------------------------------------------------------------------------------------------------------------------------------- |
| Dependency       | `io.quarkiverse.openapi.generator:quarkus-openapi-generator` `2.17.0-lts`                                                                     |
| Why that version | It is the LTS line that follows the Quarkus 3.33 LTS stream. The 2.2x non-LTS releases are not supported long term, and 3.x targets Quarkus 4 |
| Trigger          | The `generate-code` goal of `quarkus-maven-plugin`, which runs on `mvn compile`                                                               |
| Output           | `target/generated-sources/open-api/pe/aravello/infrastructure/rest/apiprocesor/generated/`                                                    |
| Generated types  | `api/ProcessesApi`, `model/ProcessRequest`, `model/ProcessResponse`, `model/ErrorResponse`        |

The contract defines `POST /api/v1/processes/{processId}?attempt=N`, a body `ProcessRequest` (`customerId`, `documentNumber` and `cardNumber` required, `enqueuedAt`), a response `ProcessResponse` (`processId`, `status` `PROCESSED` or `REJECTED`, `message`), the errors 400, 401, 429 and 500, and five required header parameters (no security scheme): `Authorization`, `X-Correlation-Id`, `X-Channel-Id`, `X-Request-Id` (uuid) and `X-Source-System`.

The codegen configuration in `application.yml`:

```yaml
quarkus:
  openapi-generator:
    codegen:
      input-base-dir: src/main/resources/openapi
      spec:
        api_procesor_v1_yaml:
          base-package: pe.aravello.infrastructure.rest.apiprocesor.generated
          config-key: api-procesor
          return-response: true
```

`return-response: true` makes every method return `jakarta.ws.rs.core.Response` instead of the model, so the adapter can read the HTTP status. The adapter reads the body with `readEntity(ProcessResponse.class)` and closes the response with try-with-resources. Error statuses (4xx/5xx) never return a `Response`: the default MicroProfile exception mapper still throws `WebApplicationException`, whatever the return type, so the 401 handling below does not change.

To change the client, edit the YAML and run `mvn compile` (works in cmd and Git Bash). Never edit generated code. The spec key is the sanitized file name: `api-procesor-v1.yaml` becomes `api_procesor_v1_yaml`. Only the adapter `ApiProcesorRestAdapter` touches generated types; the application layer sees `ProcessorGateway` and the domain records only.

## 2. Where each header comes from

| Header             | Source                                            | Value                                                              |
| ------------------ | ------------------------------------------------- | ------------------------------------------------------------------ |
| `Authorization`    | Logic in `ApiProcesorRestAdapter`                 | `Bearer <token>` from the shared token cache (section 3)           |
| `X-Correlation-Id` | The inbound message                               | Stable across retries of the same message                          |
| `X-Channel-Id`     | Property `app.rest.api-procesor.headers.channel-id` | The same value on every call                                     |
| `X-Request-Id`     | Logic in `ApiProcesorRestAdapter`                 | A new UUID per call, so it differs on every retry                  |
| `X-Source-System`  | Property `app.rest.api-procesor.headers.source-system` | The same value on every call (defaults to the application name) |

### Always the same header, from a property

The contract declares every header as a parameter of the generated method, so the adapter fills all of them in one place. The fixed values come from `app.rest.api-procesor.headers`, read through `ApiProcesorProperties` (`@ConfigMapping`):

```yaml
app:
  rest:
    api-procesor:
      headers:
        channel-id: ${API_PROCESOR_CHANNEL_ID}            # X-Channel-Id
        source-system: ${quarkus.application.name}        # X-Source-System
```

- `channel-id` feeds `X-Channel-Id` and `source-system` feeds `X-Source-System`. To add another fixed header, declare it in the contract, add it to `ApiProcesorProperties.Headers` and pass it in the adapter call.
- `Authorization` is built per call as `Bearer ` plus the token read from `AccessTokenCache`; the same token value is what `invalidate(token)` receives on a `401`.

### The `X-Request-Id` logic

The adapter creates `UUID.randomUUID()` for each call. When a message is retried after the visibility timeout, `X-Correlation-Id` stays the same (it identifies the message) and `X-Request-Id` changes (it identifies the attempt). That is how API Procesor logs tell the attempts of one message apart.

## 3. The Bearer token

Many worker threads call API Procesor at the same time, and the token lasts 5 minutes. Each thread must not ask the auth server for its own token, and none may wait for one while it processes a message.

```
StartupEvent (@Priority(APPLICATION), before the consumer starts)
        │ fetch first token
        ▼
 AccessTokenCache  ◄──────────── AccessTokenRefreshJob (@Scheduled, every 15 s)
 (one token per pod)              calls refreshIfDue()
        ▲
        │ token(): volatile read
 queue01-worker-0 ... queue01-worker-15
```

- **`AuthServerRestClient`** calls `POST /oauth2/token` with no body and the query parameters `grant_type=client_credentials`, `client_id`, `client_secret` and `scope` (from `app.rest.auth-server.scope`). The response has `access_token`, `token_type` and `expires_in`. Because the auth server's contract puts the secret in the URL, never enable REST client request logging for `auth-server`: the secret would end up in the logs.
- **`AccessTokenCache`** holds one token per pod. On the hot path, `token()` is a volatile read: no lock, no network.
- **`AccessTokenRefreshJob`** fetches the first token on `StartupEvent` with `@Priority(APPLICATION)`, so it runs before the queue consumer starts (a failure at startup is not fatal). Then `@Scheduled(every = "15s", concurrentExecution = SKIP)` calls `refreshIfDue()`.
- **Refresh is due at `expiresAt - refresh-before-expiry`.** With a 5-minute token and `60s`, that is minute 4. The margin is capped at half the token lifetime.
- **Single-flight fallback.** If no usable token exists (expired), the calling thread fetches one synchronously. A `ReentrantLock` makes all concurrent callers share that one auth call.
- **A failed refresh keeps the current token** until it expires.
- **Fail fast after a failed fetch.** For `app.rest.auth-server.failure-backoff` (`5s`) after the auth server fails, callers without a token get an error at once instead of queuing behind the lock for one read timeout each. With 16 workers and a 5 s timeout, the last one would otherwise wait 80 s, past the 60 s visibility timeout.
- **A `401` drops the token and retries once.** If API Procesor rejects the token before its expiry (revoked, keys rotated), `ApiProcesorRestAdapter` calls `invalidate(token)` and repeats the call with a new token in the same delivery attempt. `invalidate` drops only the token that was rejected, so when many threads get a `401` at once, only the first one triggers a new fetch. A second `401` fails the attempt.
- **No credentials provider.** The contract has no `bearerAuth` scheme, so the generated client adds no authentication of its own: `ApiProcesorRestAdapter` reads the token from the cache and passes `Bearer <token>` as the `Authorization` argument of `createProcess`. Since the token is now an ordinary header parameter, REST client request logging for `api-procesor` would print it: keep it off too.
- `AccessToken.toString()` never prints the token.

### Why a 15-second tick and not `every = "4m"`

On the happy path both refresh at minute 4. They differ after a failed refresh:

| Minute | `every = "4m"`                              | Tick every 15 s                |
| ------ | ------------------------------------------- | ------------------------------ |
| 0:00   | Token issued (expires at 5:00)              | Token issued (expires at 5:00) |
| 4:00   | Refresh fails (auth server down)            | Refresh fails                  |
| 4:15   | Nothing                                     | Retries, succeeds: new token   |
| 5:00   | Token expires, next refresh is only at 8:00 | Healthy                        |

With a fixed 4-minute interval, a failure leaves the pod without a token for up to 3 minutes. The short tick retries within seconds, and when the token is fresh it costs one comparison. The token never adds latency to message processing.

## 4. WireMock stubs

The stubs live in `src/test/resources/wiremock/mappings/`. The load profile has copies in `wiremock-load/mappings/`, where the API stub waits 200-800 ms.

| File                               | Behavior                                                                                                                                                              |
| ---------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `auth-token.json`                  | Accepts query params client id `local-client`, secret `local-secret` and scope `api-procesor.process`; returns a `local-<random>` token with `expires_in` 300                                                    |
| `auth-token-invalid-client.json`   | Priority 10 fallback: `401 invalid_client`                                                                                                                            |
| `api-procesor-create-process.json` | Requires the Bearer token, the `attempt` query param, the headers `Authorization`, `X-Correlation-Id`, `X-Channel-Id`, `X-Request-Id` and `X-Source-System: poc-azure-queue` and the body fields `$.customerId`, `$.documentNumber` and `$.cardNumber`; returns `processId` equal to the path id |
| `api-procesor-unauthorized.json`   | Priority 10 fallback: `401`                                                                                                                                           |

`application-local.yml` points both API Procesor and the auth server to `http://localhost:8089`, with channel id `WORKER`.

## 5. Health

The readiness check `api-procesor-token` (`AccessTokenReadinessCheck`) is `DOWN` while there is no usable token, and reports `expiresAt` as data. It is a readiness check only: an auth server outage must never restart the pods, so it never feeds liveness.

## 6. Known limits

| Limit                                                  | Effect                                                                                                                                      |
| ------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------- |
| **`429` and `Retry-After` are not handled**            | Already pending, see [capacity-planning.md](capacity-planning.md)                                                                           |
| **Each pod fetches its own token**                     | N replicas mean N token requests every 4 minutes                                                                                            |
| **Kafka is a mock**                                    | It only logs. The real adapter must wait for the broker acknowledgment before returning, because the inbound message is deleted right after |

## 7. Try it locally

Start Azurite and the application as in [local-azurite.md](local-azurite.md), then, with `AZURE_STORAGE_CONNECTION_STRING` set (works in cmd and Git Bash):

```shell
az storage message put -q queue01 --content "CUST-001|12345678|4111111111111111" --only-show-errors
az storage message peek -q queue02 --only-show-errors --query "[].content" -o tsv
```

The application log shows the mock Kafka line, with the document and card numbers encrypted (`v1:` plus Base64):

```
[mock] Kafka record sent to topic processed-records, key <correlationId>: {"processId":"<messageId>","status":"PROCESSED","message":"hello world","customerId":"CUST-001","encryptedDocumentNumber":"v1:...","encryptedCardNumber":"v1:...",...}
```

The `peek` command prints nothing: on success `queue02` receives nothing. Put an invalid row such as `CUST-001|12345678` (two fields) and `peek` prints it unchanged, because it was diverted to `queue02`. Send 20 valid rows at once and the WireMock request journal shows a single token request.
