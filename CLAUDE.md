# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Purpose

Proof of concept and reference structure for an **asynchronous Quarkus worker that consumes and produces messages across queue technologies** (Azure Storage Queue now, Kafka as a pluggable alternative). No HTTP API is exposed: the app is a daemon.

Target flow:

1. On startup, a daemon polls `queue01` (Azure Storage Queue).
2. Each message is handed to a separate application service (the use case) that holds the processing logic.
3. The use case calls an external REST endpoint: `POST` with JSON body, path params, query params and headers. It responds with a JSON body containing `hello world`.
4. The use case publishes that response body as a new message to `queue02`.
5. Only after a successful publish is the original message deleted from `queue01`.

## Commands

No Maven wrapper is committed; use the system `mvn`.

```shell
npm install --prefix .azurite azurite@3.38.0                                                        # Azurite into the local, git-ignored .azurite folder
.azurite\node_modules\.bin\azurite-queue --location .azurite\data --queuePort 10001 --skipApiVersionCheck   # start it (cmd); delete .azurite to reset
docker compose up -d                      # alternative: Azurite on :10001 with queue01/queue02 created
mvn quarkus:dev -Dquarkus.profile=local   # Azurite + WireMock stub (src/test/resources/wiremock) on :8089
mvn quarkus:dev -Plocal                   # same, via the Maven `local` profile
ENABLE_MAVEN_LOCAL_PROFILE=true mvn quarkus:dev   # same, profile activated by env var (cmd: set ENABLE_MAVEN_LOCAL_PROFILE=true&& mvn quarkus:dev)
mvn test -P '!local'                      # the `local` profile sets skipTests=true: disable it to run tests
mvn quarkus:dev -Dquarkus.profile=local,load   # load test: greeting stub answers in 200-800 ms (docs/load-testing.md)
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
- Kafka (when added): `quarkus-messaging-kafka` or the plain Kafka client, behind the same ports as Azure.
- REST client: `quarkus-rest-client` + `quarkus-rest-client-jackson`. `quarkus-wiremock` is in the pom to stub the external API in dev/test.
- Config in YAML (`application.yml`, `application-local.yml`), bound with `@ConfigMapping` interfaces.
- Unit tests: JUnit 5 + Mockito (`mockito-junit-jupiter`), plain unit tests without `@QuarkusTest`. Mockito runs as a `-javaagent` in surefire (no self-attach). Azure SDK classes built with `new` (e.g. `QueueClientBuilder`) are isolated with `Mockito.mockConstruction(..., withSettings().defaultAnswer(RETURNS_SELF), ...)`; see `AzureQueueClientTest`. `AzureQueueConsumerTest` drives the real poller and worker threads by calling `onStart(null)`/`onStop(null)` and waits with Mockito `timeout(...)`/`after(...)` instead of sleeps.

## Architecture (clean / hexagonal)

Base package: `pe.aravello`. Dependencies point inward only.

```
domain/          Pure Java: MessageContext record, domain exceptions. No Quarkus, Azure or Jakarta imports.
application/
  port/in/       Use case interfaces (ProcessMessageUseCase)
  port/out/      Outbound ports: MessagePublisher, GreetingGateway (REST)
  service/       Use case implementations: orchestrate REST call -> publish
infrastructure/
  config/            WorkerConfig (@ConfigMapping, worker.* tuning)
  health/            @Liveness/@Readiness checks reading AzureQueueConsumer.status()
  logging/           MessageLogContext (MDC binding)
  rest/              @RegisterRestClient interface + GreetingGateway adapter
  messaging/azure/   AzureQueueClient/AzureQueueProperties bases, shared HttpClient producer,
                     AzureQueueConsumer (queue01 daemon), AzureQueueMessagePublisher (queue02)
  messaging/azure/queueNN/   QueueNNProperties + QueueNNClient, one package per queue
  messaging/kafka/   (future) Kafka adapters implementing the same ports
```

`docs/azure-queue-consumer.md` explains the consumer's design, the cases it covers and its known limits; read it before changing `AzureQueueConsumer`.

Key rules:

- The consumer daemon (infrastructure) only does transport: receive, delegate to the inbound port, then delete or leave the message. Business logic lives in `application/service`.
- The application layer never sees `QueueClient`, `QueueMessageItem` or REST client types; adapters map to domain types.
- Each queue (`queue01`, `queue02`, ...) is configured independently with exactly two properties: `name` and `connection-string`.
- One typed client bean per queue, no CDI qualifiers. To add a queue `queueNN`, create package `infrastructure/messaging/azure/queueNN/` with:
  1. `QueueNNProperties extends AzureQueueProperties`, annotated `@ConfigMapping(prefix = "azure.storage.queues.queueNN")`.
  2. `QueueNNClient extends AzureQueueClient`, annotated `@Singleton` (not `@ApplicationScoped`: the base class has no no-args constructor, so it cannot be proxied), with a constructor `(QueueNNProperties, HttpClient)` calling `super`.
  3. The `azure.storage.queues.queueNN` block in `application.yml`.
  Then inject `QueueNNClient` wherever needed. All clients share the single `HttpClient` from `AzureHttpClientProducer`.
- Message context: the immutable `domain.model.MessageContext` record is passed explicitly through every port. Do not use `ThreadLocal`, `ScopedValue` (preview in Java 21) or request-scoped beans to carry it.
- Log correlation: `AzureQueueConsumer` processes each message end to end on one worker thread and binds `messageId`/`correlationId` to the MDC via `MessageLogContext` (try-with-resources). Keep the per-message flow synchronous on that thread; if work is ever handed to another thread or a reactive pipeline, the MDC must be copied explicitly.
- Concurrency: a semaphore caps in-flight messages per pod, and the poller only receives as many messages as there are free permits (`worker.*` config).

## Coding conventions

- All code, identifiers, comments, logs and config keys in **English**.
- Lombok: `@JBossLog` for logging, `@RequiredArgsConstructor` with `private final` fields for constructor injection. No field `@Inject`.
- Avoid CDI qualifiers; prefer a dedicated type per dependency (see the queue clients). Where a qualifier is unavoidable (`@RestClient`), write the constructor by hand with the qualifier on the parameter. Lombok does not copy qualifiers to the generated constructor, and `lombok.copyableAnnotations` is intentionally not used.
- Queue client subclasses also need a hand-written constructor, since they must call `super(...)`.
- Beans: `@ApplicationScoped` by default.

## Runtime and scaling concerns

Every pod runs with **1.5 GiB RAM and 2 CPUs**, and **multiple replicas** consume the same queue concurrently. `docs/capacity-planning.md` covers sizing, `worker.concurrency` tuning and KEDA autoscaling (the workload is I/O bound: scale on queue length, not CPU). Design for that:

- Competing consumers rely on Azure's visibility timeout. Delete a message only after `queue02` publish succeeds; otherwise it reappears. Size the visibility timeout above the worst-case processing time (REST call + publish).
- Processing is at-least-once: duplicates are possible across pods, so downstream handling must be idempotent.
- Poison messages: when `dequeueCount > worker.max-delivery-attempts` the consumer logs the payload at ERROR and deletes the message (it is lost). A `queue01-poison` queue with an error envelope is the proposed replacement, still pending a decision.
- Keep concurrency bounded for 2 CPUs (batch size up to 32 per receive, fixed pool of `worker.concurrency` platform threads plus a semaphore). Back off when the queue is empty instead of busy-polling.
- Health (`quarkus-smallrye-health`, management port 9000, main HTTP server disabled with `quarkus.http.host-enabled=false`): liveness fails only when the poller thread died or stalled beyond `worker.poller-stall-timeout`; readiness fails while receives fail. Never make liveness depend on Azure or the REST API: an outage would restart every replica without fixing anything.
- Azure Storage Queue targets (2,000 per queue, 20,000 per account) are request rates: each message costs about 2 operations on `queue01` (put + delete + 1/32 receive). There is no rate limiter yet: throughput is `concurrency / W`, so a faster API raises the request rate. `docs/capacity-planning.md` section 7 sizes a 1M-record bulk job loaded while it is processed.
- Start the daemon on `StartupEvent` and stop it cleanly on `ShutdownEvent` so in-flight messages finish before the pod terminates.
- Set REST client connect/read timeouts explicitly.

## Local environment

`docs/local-azurite.md` is the source of truth for Azurite (Node.js in the local `.azurite` folder, or Docker Compose), configuration values and queue clients. Gotchas found while verifying it:

- The Azure CLI rejects `UseDevelopmentStorage=true`; use the explicit `devstoreaccount1` connection string, ideally via `AZURE_STORAGE_CONNECTION_STRING`. The Java SDK accepts the shortcut.
- In Git Bash, `az ... -o tsv` ends lines with `\r\n`: strip with `tr -d '\r'` before reusing values such as `popReceipt`, or Azurite answers `Authentication failure`.
- Maven `local` profile (pom.xml): sets `quarkus.profile=local`, skips tests and JaCoCo, and disables container-based Dev Services one by one. Never use the global `quarkus.devservices.enabled=false`: it also kills the WireMock Dev Service even when WireMock is explicitly enabled. It activates with env `ENABLE_MAVEN_LOCAL_PROFILE=true`, which the docs set on the same line as the command. The name must stay upper case (Maven on Windows upper-cases `env.*` keys). In cmd write `set ENABLE_MAVEN_LOCAL_PROFILE=true&& mvn ...` with no space before `&&`: a space makes the value `true ` and the profile stays off. Verify test results with `-P '!local'` if the env var is set in your shell.
- Load tests (`docs/load-testing.md`): start Azurite with `--inMemoryPersistence` (disk mode segfaulted under load) and keep the backlog at or below about 5,000 messages; Azurite slows down sharply as a queue grows and tops out near 40 msg/s for this flow. Never `az storage message clear` a large queue: it hangs Azurite. The WireMock Dev Service has 25 request threads and no setting to change them, so delayed responses cap it near 50 req/s; above `WORKER_CONCURRENCY=16` use WireMock standalone with `--async-response-enabled`.
- On Windows, stopping `mvn quarkus:dev` from a background task can leave the Quarkus `java.exe` child running and holding port 8089. Check the port and stop that process before restarting.

## Documentation rules

- **Every document has a Spanish version.** Each English Markdown document (`README.md`, everything under `docs/`) has a Latin American Spanish twin next to it with the `.es.md` suffix: `README.es.md`, `docs/local-azurite.es.md`, and so on. Each version links to the other in its first lines.
  - Spanish for Peru and Mexico: neutral Latin American, `tú` (no voseo, no `vosotros`), vocabulary such as `computadora`, `archivo`, `carpeta`, `celular`.
  - Code blocks, commands, file names, identifiers, configuration keys and log lines stay exactly as in English. Translate only prose, headings, table text and comments that explain steps.
  - Change both versions in the same commit; never leave them out of sync.
  - `CLAUDE.md` is guidance for Claude, not user documentation, and stays in English only.
- **Tools must not need admin rights.** Corporate machines often block admin access and package managers. Recommend portable ZIPs or per-user installers (Node.js ZIP, Azure CLI ZIP, Storage Explorer "Install for me only"). Never suggest `winget`, Chocolatey or other package managers, global installs (`npm install -g`) or MSI installers that need elevation. Install project tools in a local, git-ignored folder when possible, so deleting the folder resets them.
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
