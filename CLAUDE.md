# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Purpose

Proof of concept and reference structure for an **asynchronous Quarkus worker that consumes and produces messages across queue technologies** (Azure Storage Queue now, Kafka as a pluggable alternative). No HTTP API is exposed: the app is a daemon.

Target flow:

1. On startup, a daemon polls `queue01` (Azure Storage Queue).
2. Each message, one row of fields separated by `|`, is handed to a separate application service (the use case) that holds the processing logic. `RecordParser` (`PipeDelimitedRecordParser`) maps the first 3 fields to `CustomerRecord(customerId, documentNumber, cardNumber)`; extra trailing fields are ignored.
3. The use case calls API Procesor with the record (`customerId`, `documentNumber`, `cardNumber`, `enqueuedAt`): `POST` with JSON body, path param, query param and headers, authenticated with a Bearer token. The REST client is generated from an OpenAPI contract. The token comes from an auth server (client credentials: `POST /oauth2/token` with `grant_type`, `client_id`, `client_secret` and `scope` as query params, no body) and is cached and refreshed in the background, shared by all worker threads.
4. `ProcessedRecordEventFactory` builds the `ProcessedRecordEvent` and encrypts the document and card numbers with `FieldEncryptor` (`AesGcmFieldEncryptor`, AES-256-GCM, output `v1:` + Base64(IV + ciphertext + tag), field name bound as GCM AAD so swapped values fail to decrypt; consumers must pass the same field name). The use case sends the event to Kafka (mock adapter that only logs, for now).
5. `queue02` is the failed-message queue: when the message cannot be processed, the use case publishes the ORIGINAL text, unchanged, to `queue02` (`FailedMessagePublisher`) so another flow can handle it. On success nothing is written to `queue02`.
6. The original message is deleted from `queue01` only after the use case returns (processed or diverted); if it throws, the message is redelivered. The use case returns a `ProcessingOutcome` (`PROCESSED` or `DIVERTED`, with the event or the reason).

## Commands

No Maven wrapper is committed; use the system `mvn`.

```shell
npm install --prefix .azurite azurite@3.38.0                                                        # Azurite into the local, git-ignored .azurite folder
.azurite\node_modules\.bin\azurite-queue --location .azurite\data --queuePort 10001 --skipApiVersionCheck   # start it (cmd); delete .azurite to reset
docker compose up -d                      # alternative: Azurite on :10001 with queue01/queue02 created
mvn quarkus:dev -Dquarkus.profile=local   # Azurite + WireMock stubs (src/test/resources/wiremock) on :8089
ENABLE_MAVEN_LOCAL_PROFILE=true mvn quarkus:dev   # Maven `local` profile: quarkus.profile=local,mock-queue, no Azurite (cmd: set ENABLE_MAVEN_LOCAL_PROFILE=true&& mvn quarkus:dev)
ENABLE_MAVEN_LOCAL_PROFILE=true mvn quarkus:dev -Dquarkus.profile=local   # Maven profile, but against Azurite (-D overrides the profile's value)
curl -X POST http://localhost:8090/mock-queue/queue01/messages -d '{"name":"world"}'   # feed the flow in mock-queue (docs/mock-queue.md)
mvn test -P '!local'                      # the `local` profile sets skipTests=true: disable it to run tests
mvn quarkus:dev -Dquarkus.profile=local,load   # load test: API Procesor stub answers in 200-800 ms (docs/load-testing.md)
mvn compile                           # also generates the API Procesor client (target/generated-sources/open-api)
mvn clean package                     # build target/quarkus-app/quarkus-run.jar
mvn clean package -DskipTests
mvn test -Dtest=ClassName#method      # single test; do not call `mvn surefire:test` directly (skips dependency:properties, so the Mockito -javaagent path is unresolved and the fork crashes)
mvn test                              # JaCoCo report: target/site/jacoco/index.html (jacoco.csv for per-class numbers)
java -jar target/quarkus-app/quarkus-run.jar
```

## Stack and constraints

- Java 21 (`maven.compiler.release=21`), Quarkus platform **3.33.2**.
- **No virtual threads.** Production runs on Java 21, where a virtual thread blocking inside `synchronized` pins its carrier; with 2 CPUs that can stall the pod. Use platform threads (`Thread.ofPlatform()`, fixed pools). Revisit only if the runtime moves to Java 24+ (JEP 491).
- Azure: use the official SDK `com.azure:azure-storage-queue` (`QueueClient`). **Do not use Camel** (`camel-quarkus-azure-*`).
- Kafka: behind the `EventPublisher` port. Today only a mock adapter that logs; the real one (`quarkus-messaging-kafka` or the plain client) must wait for the broker ack before returning, because the inbound message is deleted right after. Config prefix is `app.kafka-producer`, never `kafka.` (SmallRye Reactive Messaging reads that as defaults for every channel).
- REST client: `quarkus-rest-client` + `quarkus-rest-client-jackson`. `quarkus-wiremock` is in the pom to stub API Procesor and the auth server in dev/test.
- API Procesor client: generated by `io.quarkiverse.openapi.generator:quarkus-openapi-generator` `2.17.0-lts` (LTS line for Quarkus 3.33; 3.x targets Quarkus 4) from `src/main/resources/openapi/api-procesor-v1.yaml`. Token refresh uses `quarkus-scheduler`.
- Config in YAML (`application.yml`, `application-local.yml`), bound with `@ConfigMapping` interfaces. Every application-owned key lives under `app.` (for example `app.rest`, `app.worker`); framework keys stay under `quarkus.*`.
- Unit tests: JUnit 5 + Mockito (`mockito-junit-jupiter`), plain unit tests without `@QuarkusTest`. Mockito runs as a `-javaagent` in surefire (no self-attach). Azure SDK classes built with `new` (e.g. `QueueClientBuilder`) are isolated with `Mockito.mockConstruction(..., withSettings().defaultAnswer(RETURNS_SELF), ...)`; see `AzureQueueClientTest`. `AzureQueueConsumerTest` drives the real poller and worker threads by calling `onStart(null)`/`onStop(null)` and waits with Mockito `timeout(...)`/`after(...)` instead of sleeps.

OpenAPI generator gotchas:

- In the 2.x LTS line the codegen keys use the `quarkus.openapi-generator.codegen.*` prefix. The online docs for newer versions show `quarkus.openapi-generator.client.*`, which does not apply here.
- `mvn generate-sources` alone does not run Quarkus codegen; use `mvn compile`.
- The spec key is the sanitized file name: `api-procesor-v1.yaml` -> `api_procesor_v1_yaml`.
- `return-response: true` is set: generated methods return `jakarta.ws.rs.core.Response`. Always close it (try-with-resources) and read the body with `readEntity`. 4xx/5xx still throw `WebApplicationException` (the default exception mapper ignores the return type).

## Architecture (clean / hexagonal)

Base package: `pe.aravello`. Dependencies point inward only.

```
domain/          Pure Java: MessageContext, CustomerRecord, ProcessedRecordEvent, ProcessingOutcome, domain exceptions. No Quarkus, Azure or Jakarta imports.
application/
  port/in/       Use case interfaces (ProcessMessageUseCase)
  port/out/      Outbound ports: RecordParser, ProcessorGateway (REST), FieldEncryptor, EventPublisher (Kafka), FailedMessagePublisher (queue02)
  service/       Use case implementations: parse -> API Procesor -> encrypt -> Kafka; failures -> queue02 (ProcessMessageService, ProcessedRecordEventFactory, RetryPolicy)
infrastructure/
  config/            WorkerConfig (@ConfigMapping, app.worker.* tuning)
  config/keyvault/   KeyVaultConfigSourceFactory: SmallRye config source that reads secrets from Azure Key Vault at startup
  health/            @Liveness/@Readiness checks reading AzureQueueConsumer.status()
  logging/           MessageLogContext (MDC binding)
  rest/apiprocesor/  ProcessorGateway adapter (ApiProcesorRestAdapter) + ApiProcesorProperties (app.rest.api-procesor.headers)
                     (generated client lives in target/generated-sources/open-api/.../apiprocesor/generated)
  rest/auth/         AuthServerRestClient, AccessTokenCache, AccessTokenRefreshJob
  messaging/azure/   AzureQueueClient/AzureQueueProperties bases, shared HttpClient producer,
                     AzureQueueConsumer (queue01 daemon), AzureQueueFailedMessagePublisher (queue02)
  messaging/azure/queueNN/   QueueNNProperties + QueueNNClient, one package per queue
  messaging/kafka/   MockKafkaEventPublisher (EventPublisher; logs only)
  parsing/           PipeDelimitedRecordParser (RecordParser)
  security/          AesGcmFieldEncryptor (FieldEncryptor) + EncryptionProperties (app.encryption.key)
  messaging/mock/    mock-queue build profile: MockQueueResource (POST /mock-queue/queue01/messages, port 8090)
                     and MockQueueFailedMessagePublisher replace the Azure consumer and queue02 publisher
```

`docs/azure-queue-consumer.md` explains the consumer's design, the cases it covers and its known limits; read it before changing `AzureQueueConsumer`.

Key rules:

- The consumer daemon (infrastructure) only does transport: receive, delegate to the inbound port, then delete or leave the message. Business logic lives in `application/service`.
- Retry policy lives in the use case, not in the consumer: `ProcessMessageService` with `RetryPolicy` (from `app.worker.max-delivery-attempts`, default 5). An unparseable row (`InvalidMessageException`) is diverted to `queue02` at once; any other failure is thrown (redelivered by the visibility timeout) except on the last attempt, where it is diverted; `dequeueCount > max` is diverted without processing; if `queue02` itself fails the use case throws, so the message is redelivered. The consumer never deletes poison messages: return means delete, throw means leave.
- `queue02` holds failed messages with their original text, unchanged. Nothing is written to it on success.
- Never log sensitive fields (document and card numbers). `CustomerRecord.toString()` masks them, the mock `queue02` publisher logs only the length, and the WireMock dev service request log is set to WARN in `application-local.yml` because it logged bodies, Bearer tokens and the client secret (inspect stub traffic with `GET http://localhost:8089/__admin/requests`).
- `ENCRYPTION_KEY` (config `app.encryption.key`) is a secret: Base64 of 32 bytes, generated with `openssl rand -base64 32`. The app fails at startup if it is missing (from both the env var and Key Vault) or not 32 bytes. Only the `local` profile carries a public, development-only key; never reuse it elsewhere.
- The application layer never sees `QueueClient`, `QueueMessageItem`, REST client types or generated OpenAPI types; adapters map to domain types (`ProcessingResult`).
- Generated client code is never edited: change `api-procesor-v1.yaml` and run `mvn compile`.
- The Bearer token comes only from `AccessTokenCache`. Never fetch tokens on the request path, except the cache's own single-flight fallback when no usable token exists. `AccessTokenRefreshJob` keeps it fresh with a 15 s tick (not a fixed 4 m interval, so a failed refresh is retried within seconds). After a failed fetch, callers fail fast for `app.rest.auth-server.failure-backoff` instead of queuing behind the lock (16 workers x 5 s timeout would exceed the visibility timeout). On a 401, `ApiProcesorRestAdapter` calls `invalidate(token)` (drops only that token) and retries once in the same attempt. Never log the token, and never enable REST client request logging for `auth-server` (its contract puts the client secret in the query string) or for `api-procesor` (it would print the `Authorization` header).
- Secrets (`ENCRYPTION_KEY`, `AUTH_CLIENT_SECRET`, `QUEUE01_CONNECTION_STRING`, `QUEUE02_CONNECTION_STRING`) come from Azure Key Vault on AKS via `KeyVaultConfigSourceFactory`, a `ConfigSourceFactory` (registered in `META-INF/services`), not a CDI bean: `@ConfigMapping` validation runs before beans exist. It reads each name in `app.key-vault.secret-names` once, only when `app.key-vault.url` (`KEY_VAULT_URL`) is set, with `WorkloadIdentityCredential` (never `DefaultAzureCredential`: on a misconfigured pod it falls through slowly to other credentials), an explicit JDK `HttpClient` and short timeouts (3 s connect, 10 s response, 2 retries) so failures fit the startup probe, and exposes it as `app.key-vault.secrets.<name>` at ordinal 275. `application.yml` uses `${ENV_VAR:${app.key-vault.secrets.<name>}}`: env vars (300) still win. A missing or empty secret stops startup. Quarkus also calls the factory during the build (`ExecutionMode.UNSET`); it is a no-op then, so builds never contact Key Vault. To add a secret, add its name (letters, digits, dashes) to `secret-names` and reference it in `application.yml`. See `docs/azure-key-vault.md`.
- Header sources are fixed, and `ApiProcesorRestAdapter` fills all of them in the generated method call (the contract declares them as header parameters; there is no security scheme and no credentials provider): `Authorization` is `Bearer ` + the token from `AccessTokenCache`, `X-Correlation-Id` from the message, `X-Channel-Id` from `app.rest.api-procesor.headers.channel-id`, `X-Request-Id` a new UUID per call, `X-Source-System` from `app.rest.api-procesor.headers.source-system`. See `docs/api-procesor-client.md`.
- Each queue (`queue01`, `queue02`, ...) is configured independently with exactly two properties: `name` and `connection-string`.
- One typed client bean per queue, no CDI qualifiers. To add a queue `queueNN`, create package `infrastructure/messaging/azure/queueNN/` with:
  1. `QueueNNProperties extends AzureQueueProperties`, annotated `@ConfigMapping(prefix = "app.azure.storage.queues.queueNN")`.
  2. `QueueNNClient extends AzureQueueClient`, annotated `@Singleton` (not `@ApplicationScoped`: the base class has no no-args constructor, so it cannot be proxied), with a constructor `(QueueNNProperties, HttpClient)` calling `super`.
  3. The `app.azure.storage.queues.queueNN` block in `application.yml`.
  Then inject `QueueNNClient` wherever needed. All clients share the single `HttpClient` from `AzureHttpClientProducer`.
- Message context: the immutable `domain.model.MessageContext` record is passed explicitly through every port. Do not use `ThreadLocal`, `ScopedValue` (preview in Java 21) or request-scoped beans to carry it.
- Log correlation: `AzureQueueConsumer` processes each message end to end on one worker thread and binds `messageId`/`correlationId` to the MDC via `MessageLogContext` (try-with-resources). Keep the per-message flow synchronous on that thread; if work is ever handed to another thread or a reactive pipeline, the MDC must be copied explicitly.
- Concurrency: a semaphore caps in-flight messages per pod, and the poller only receives as many messages as there are free permits (`app.worker.*` config).

## Coding conventions

- All code, identifiers, comments, logs and config keys in **English**.
- Lombok: `@JBossLog` for logging, `@RequiredArgsConstructor` with `private final` fields for constructor injection. No field `@Inject`.
- Avoid CDI qualifiers; prefer a dedicated type per dependency (see the queue clients). Where a qualifier is unavoidable (`@RestClient`), write the constructor by hand with the qualifier on the parameter. Lombok does not copy qualifiers to the generated constructor, and `lombok.copyableAnnotations` is intentionally not used.
- Queue client subclasses also need a hand-written constructor, since they must call `super(...)`.
- Beans: `@ApplicationScoped` by default.

## Runtime and scaling concerns

Every pod runs with **1.5 GiB RAM and 2 CPUs**, and **multiple replicas** consume the same queue concurrently. `docs/capacity-planning.md` covers sizing, `app.worker.concurrency` tuning and KEDA autoscaling (the workload is I/O bound: scale on queue length, not CPU). Design for that:

- Competing consumers rely on Azure's visibility timeout. Delete a message only after the use case returns (event sent to Kafka, or original text diverted to `queue02`); otherwise it reappears. Size the visibility timeout above the worst-case processing time (REST call + Kafka send, or a divert to `queue02`).
- Processing is at-least-once: duplicates are possible across pods, so downstream handling must be idempotent.
- Poison messages: they are no longer lost. The use case diverts them, with their original text, to `queue02` (unparseable rows at once, other failures on the last attempt, or when `dequeueCount > app.worker.max-delivery-attempts`). The `queue01-poison` idea is superseded by `queue02`; the reason of each divert is only in the application log, not in the queue.
- Keep concurrency bounded for 2 CPUs (batch size up to 32 per receive, fixed pool of `app.worker.concurrency` platform threads plus a semaphore). Back off when the queue is empty instead of busy-polling.
- Health (`quarkus-smallrye-health`, management port 9000, main HTTP server disabled with `quarkus.http.host-enabled=false`): liveness fails only when the poller thread died or stalled beyond `app.worker.poller-stall-timeout`; readiness fails while receives fail. Never make liveness depend on Azure or the REST API: an outage would restart every replica without fixing anything.
- Azure Storage Queue targets (2,000 per queue, 20,000 per account) are request rates: each message costs about 2 operations on `queue01` (put + delete + 1/32 receive). There is no rate limiter yet: throughput is `concurrency / W`, so a faster API raises the request rate. `docs/capacity-planning.md` section 7 sizes a 1M-record bulk job loaded while it is processed.
- Start the daemon on `StartupEvent` and stop it cleanly on `ShutdownEvent` so in-flight messages finish before the pod terminates.
- Set REST client connect/read timeouts explicitly.
- Readiness also has `api-procesor-token` (`AccessTokenReadinessCheck`), `DOWN` while no usable token exists. Readiness only, never liveness.

## Local environment

`mock-queue` profile (`docs/mock-queue.md`): Azure beans that must not exist in it (`AzureQueueConsumer`, its health checks, `AzureQueueFailedMessagePublisher`) carry `@UnlessBuildProfile(MockQueueProfile.NAME)`; mock beans carry `@IfBuildProfile`. It is a build profile: a `prod` jar never contains the endpoint. A new Azure-only bean that would connect at startup needs the same `@UnlessBuildProfile`. In PowerShell, `-D` arguments with dots or commas must be quoted (`'-Dquarkus.profile=local,mock-queue'`). Port 8090, because Docker Desktop and WSL hold 8080 on this machine.

`docs/local-azurite.md` is the source of truth for Azurite (Node.js in the local `.azurite` folder, or Docker Compose), configuration values and queue clients. Gotchas found while verifying it:

- The Azure CLI rejects `UseDevelopmentStorage=true`; use the explicit `devstoreaccount1` connection string, ideally via `AZURE_STORAGE_CONNECTION_STRING`. The Java SDK accepts the shortcut.
- In Git Bash, `az ... -o tsv` ends lines with `\r\n`: strip with `tr -d '\r'` before reusing values such as `popReceipt`, or Azurite answers `Authentication failure`.
- Maven `local` profile (pom.xml): sets `quarkus.profile=local,mock-queue` (no Azurite; pass `-Dquarkus.profile=local` to use Azurite), skips tests and JaCoCo, and disables container-based Dev Services one by one. Never use the global `quarkus.devservices.enabled=false`: it also kills the WireMock Dev Service even when WireMock is explicitly enabled. It activates with env `ENABLE_MAVEN_LOCAL_PROFILE=true`, which the docs set on the same line as the command. The name must stay upper case (Maven on Windows upper-cases `env.*` keys). In cmd write `set ENABLE_MAVEN_LOCAL_PROFILE=true&& mvn ...` with no space before `&&`: a space makes the value `true ` and the profile stays off. Verify test results with `-P '!local'` if the env var is set in your shell.
- Load tests (`docs/load-testing.md`): start Azurite with `--inMemoryPersistence` (disk mode segfaulted under load) and keep the backlog at or below about 5,000 messages; Azurite slows down sharply as a queue grows and tops out near 40 msg/s for this flow. Never `az storage message clear` a large queue: it hangs Azurite. The WireMock Dev Service has 25 request threads and no setting to change them, so delayed responses cap it near 50 req/s; above `WORKER_CONCURRENCY=16` use WireMock standalone with `--async-response-enabled`.
- On Windows, stopping `mvn quarkus:dev` from a background task can leave the Quarkus `java.exe` child running and holding port 8089. Check the port and stop that process before restarting.

## Documentation rules

- **Every document has a Spanish version.** Each English Markdown document (`README.md`, everything under `docs/`) has a Latin American Spanish twin next to it with the `.es.md` suffix: `README.es.md`, `docs/local-azurite.es.md`, and so on. Each version links to the other in its first lines.
  - Spanish for Peru and Mexico: neutral Latin American, `tú` (no voseo, no `vosotros`), vocabulary such as `computadora`, `archivo`, `carpeta`, `celular`.
  - Code blocks, commands, file names, identifiers, configuration keys and log lines stay exactly as in English. Translate only prose, headings, table text and comments that explain steps.
  - Change both versions in the same commit; never leave them out of sync.
  - `CLAUDE.md` is guidance for Claude, not user documentation, and stays in English only.
- **Tools must not need admin rights.** Corporate machines often block admin access and package managers. Recommend portable ZIPs or per-user installers (Node.js ZIP, Azure CLI ZIP, Storage Explorer "Install for me only"). Never suggest `winget`, Chocolatey or other package managers, global installs (`npm install -g`) or MSI installers that need elevation. Install project tools in a local, git-ignored folder when possible, so deleting the folder resets them.
- **Environment variable contract.** `docs/environment-variables.md` (and its twin) holds the full `.env.example` content: every `${VAR}` that `application.yml` reads. When a property gains or loses a variable, update both docs and `.env.example` (if it exists) in the same commit. Claude Code permissions block writing `.env*` files here, so the user creates `.env.example` from that block.
- **Validate commands before documenting them**, at least in **cmd** and Git Bash on Windows. Show a cmd variant wherever the syntax differs: quoting (cmd has no single quotes), `set` vs `export`, `%VAR%`, `for /f` instead of `read`, backslashes in paths.

## Git workflow

- **Commit after every change**, as soon as it builds (and tests pass when code changed). One logical change per commit: do not mix code, docs and config refactors in one commit. Then push: `git push origin master`. Work goes directly to `master`, which tracks `origin/master`; there are no feature branches or PRs in this repository.
- **Conventional Commits**: `<type>(<scope>): <subject>`.
  - Types: `feat`, `fix`, `refactor`, `test`, `docs`, `build`, `chore`, `perf`, `ci`.
  - Scope: the area touched, for example `consumer`, `azure`, `rest`, `config`, `azurite`, `readme`, `claude`, `deps`.
  - Subject: imperative mood ("add", not "added"), lowercase, no trailing period, at most 72 characters including type and scope.
  - Body (optional, wrapped at 72): explain **why** and any non-obvious effect, not a line-by-line list of what changed. Separate it from the subject with a blank line.
  - Breaking changes: `!` after the type or scope, plus a `BREAKING CHANGE:` footer.
- **No AI attribution**: never add `Co-Authored-By` lines or any mention of AI in commit messages.
