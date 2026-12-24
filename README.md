# poc-azure-queue

> Spanish version: [README.es.md](README.es.md)

Proof of concept and reference structure for an asynchronous Quarkus worker that consumes and produces messages across queues.

The worker is a daemon (it exposes no HTTP API). For every message in `queue01` it:

1. Parses the message, a single row of fields separated by `|`, into a record (customer id, document number, card number). Extra trailing fields are ignored.
2. Calls API Procesor (`POST /api/v1/processes/{processId}` with the record as body, query param, headers and a Bearer token).
3. Builds the event and sends it to Kafka (a mock adapter that only logs, for now). The document and card numbers are encrypted first (AES-256-GCM); the event never carries them in clear text. Each value is `v1:` + Base64(12-byte IV + ciphertext + 16-byte tag), with the field name (`documentNumber`, `cardNumber`) as additional authenticated data: a consumer decrypts with the key and that same field name, and a value moved to another field fails to decrypt.
4. Deletes the original message from `queue01`, only after the event is sent.

`queue02` is the failed-message queue: when a message cannot be processed (an unparseable row at once, any other failure after `WORKER_MAX_DELIVERY_ATTEMPTS` deliveries), its original text is stored there unchanged so another flow can handle it. On success nothing is written to `queue02`. The flow that reads `queue02` must be idempotent: a message can land there after it already reached API Procesor or Kafka (for example, Kafka failed on the last attempt, or the delete failed after a success and the redelivery is over the limit).

The REST client is generated from an OpenAPI contract, and one Bearer token per pod is refreshed in the background. See [docs/api-procesor-client.md](docs/api-procesor-client.md).

Delivery is at-least-once and the worker is designed to run as several replicas in parallel (1.5 GiB RAM and 2 CPUs per pod). See [docs/azure-queue-consumer.md](docs/azure-queue-consumer.md) for how the consumer works.

## Tech stack

- Java 21, Quarkus 3.33, Maven
- Azure Storage Queue with the official Azure SDK (`azure-storage-queue`), on the JDK HTTP client
- Quarkus REST Client, with the client generated from OpenAPI by `quarkus-openapi-generator` (LTS line), and Quarkus Scheduler
- Kafka behind a port, with a mock adapter for now
- Lombok, JBoss Logging
- WireMock (dev service) to stub API Procesor and the auth server locally
- JUnit 5, Mockito and JaCoCo for unit tests

## Requirements

- JDK 21 or later and Maven 3.9 or later. The project has no Maven wrapper.
- Node.js 22 or later, to run Azurite, the Azure Storage emulator.
- Azure CLI, to create queues and send test messages.

None of them needs admin rights: Node.js and the Azure CLI have official portable ZIP packages. See [Tools without admin rights](docs/local-azurite.md#tools-without-admin-rights). Docker Compose is an alternative for Azurite only if Docker Desktop is already installed.

## Run locally

Full guide, options and troubleshooting: [docs/local-azurite.md](docs/local-azurite.md). The commands below are for cmd; the guide also shows the Git Bash and PowerShell versions.

**1. Install and start Azurite** in the project's `.azurite` folder (ignored by git; delete it to start from scratch):

```bat
npm install --prefix .azurite azurite@3.38.0
.azurite\node_modules\.bin\azurite-queue --location .azurite\data --queuePort 10001 --skipApiVersionCheck
```

**2. Create the queues** from a second terminal:

```bat
set AZURE_STORAGE_CONNECTION_STRING=DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;
az storage queue create -n queue01 --only-show-errors
az storage queue create -n queue02 --only-show-errors
```

**3. Start the application** with the `local` profile. It points to Azurite and starts the WireMock stubs (API Procesor and auth server) on port 8089. Set `ENABLE_MAVEN_LOCAL_PROFILE=true` on the same line to enable the [Maven local profile](#maven-local-profile) (recommended), and pass `-Dquarkus.profile=local`: the Maven profile alone starts `local,mock-queue`, which replaces the queues with an HTTP endpoint and does not use Azurite ([docs/mock-queue.md](docs/mock-queue.md)). PowerShell needs the `-D` argument in quotes:

```shell
# Git Bash, Linux, macOS
ENABLE_MAVEN_LOCAL_PROFILE=true mvn quarkus:dev -Dquarkus.profile=local
```

```bat
:: cmd
set ENABLE_MAVEN_LOCAL_PROFILE=true&& mvn quarkus:dev -Dquarkus.profile=local
```

```powershell
# PowerShell
$env:ENABLE_MAVEN_LOCAL_PROFILE='true'; mvn quarkus:dev '-Dquarkus.profile=local'
```

Without it, select the Quarkus profile by hand:

```shell
mvn quarkus:dev -Dquarkus.profile=local
```

**4. Try the flow** in the terminal where `AZURE_STORAGE_CONNECTION_STRING` is set. A message is one row with the fields separated by `|`: the first one is valid, the second one has only two fields. Use double quotes (cmd has no single quotes):

```bat
az storage message put -q queue01 --content "CUST-001|12345678|4111111111111111" --only-show-errors
az storage message put -q queue01 --content "CUST-001|12345678" --only-show-errors
az storage message peek -q queue02 --only-show-errors --query "[].content" -o tsv
```

The last command prints `CUST-001|12345678`: the invalid row went to `queue02` unchanged, while the valid one wrote nothing there. The application log shows every step of the valid row with the same `messageId`, including the Kafka mock. The document and card numbers appear encrypted (`v1:...`), never in clear text:

```
DEBUG [pe.ar.ap.se.ProcessMessageService] (queue01-worker-0) [messageId=2ca5aa47-...] Processing message, attempt 1
INFO  [pe.ar.in.me.ka.MockKafkaEventPublisher] (queue01-worker-0) [messageId=2ca5aa47-...] [mock] Kafka record sent to topic processed-records, key <correlationId>: {"processId":"2ca5aa47-...","status":"PROCESSED","message":"hello world","customerId":"CUST-001","encryptedDocumentNumber":"v1:...","encryptedCardNumber":"v1:...",...}
INFO  [pe.ar.ap.se.ProcessMessageService] (queue01-worker-0) [messageId=2ca5aa47-...] Message processed with status PROCESSED and sent to Kafka
```

**5. Check the health probes** on the management port (`curl` ships with Windows 10 and later):

```shell
curl localhost:9000/q/health/live
curl localhost:9000/q/health/ready
```

Both return `"status": "UP"`; readiness lists two checks, the consumer and `api-procesor-token` (a usable Bearer token is cached). Stop Azurite and, within about 30 seconds, readiness turns `DOWN` while liveness stays `UP`: an Azure outage is not a reason to restart the pod. The [consumer design](docs/azure-queue-consumer.md#37-health-probes-status) explains why.

## Maven local profile

The `pom.xml` has a Maven profile named `local` for day-to-day development. When it is active:

| Setting | Effect |
|---|---|
| `quarkus.profile=local,mock-queue` | Quarkus starts with `application-local.yml` (WireMock stubs) plus [`mock-queue`](docs/mock-queue.md): an HTTP endpoint replaces the queues, so `mvn quarkus:dev` needs neither extra flags nor Azurite. Add `-Dquarkus.profile=local` to use Azurite instead |
| `skipTests=true`, `jacoco.skip=true` | Unit tests and the coverage report are skipped in every Maven command |
| `quarkus.test.continuous-testing=disabled` | Dev mode does not prepare continuous testing |
| `quarkus.analytics.disabled=true` | No Quarkus build analytics prompt or upload |
| `quarkus.*.devservices.enabled=false` | Every Dev Service that starts containers is off: Docker Compose, Kubernetes, HashiCorp Vault, Kafka, AMQP, RabbitMQ, Pulsar, Apicurio Registry, Azure Blob, databases, MongoDB, Redis, Infinispan, Elasticsearch, Keycloak and the observability stack |
| `quarkus.wiremock.devservices.enabled=true` | The WireMock Dev Service stays on: it runs in-process, without Docker, and stubs API Procesor and the auth server |

Dev Services are switched off one by one on purpose. The global switch `quarkus.devservices.enabled=false` would be shorter, but it also turns off WireMock, even when WireMock is explicitly enabled. Keys for extensions that are not in the project are harmless, so the profile keeps working when one of them is added.

Known limit: while any Dev Service is enabled (WireMock here), Quarkus still probes the container runtime at startup, which you can see as `Testcontainers` and `Docker` lines in the log. It costs about one second and does not start any container.

### Activation

The profile activates automatically when the environment variable **`ENABLE_MAVEN_LOCAL_PROFILE`** is `true`. Keep it in upper case: Maven on Windows upper-cases environment variable names before matching them.

You can also activate it for a single command without the variable:

```shell
mvn quarkus:dev -Plocal
```

### Set the variable on Windows

**Permanently, for your user** (no admin rights). Open a new terminal afterwards: already open terminals, and IDEs started before the change, do not see it.

```powershell
# PowerShell
[Environment]::SetEnvironmentVariable('ENABLE_MAVEN_LOCAL_PROFILE', 'true', 'User')
```

```bat
:: cmd
setx ENABLE_MAVEN_LOCAL_PROFILE true
```

Or with the GUI: Start menu → *Edit environment variables for your account* → **User variables** → **New** → name `ENABLE_MAVEN_LOCAL_PROFILE`, value `true`.

To remove it:

```powershell
[Environment]::SetEnvironmentVariable('ENABLE_MAVEN_LOCAL_PROFILE', $null, 'User')
```

### Set the variable on the command line

Set it on the same line as the Maven command:

```shell
# Git Bash, Linux, macOS
ENABLE_MAVEN_LOCAL_PROFILE=true mvn quarkus:dev
```

```bat
:: cmd
set ENABLE_MAVEN_LOCAL_PROFILE=true&& mvn quarkus:dev
```

```powershell
# PowerShell
$env:ENABLE_MAVEN_LOCAL_PROFILE='true'; mvn quarkus:dev
```

- **Git Bash, Linux, macOS**: the variable applies to that command only.
- **cmd**: write `&&` right after `true`, with no space. `set ENABLE_MAVEN_LOCAL_PROFILE=true && mvn quarkus:dev` stores `true ` with a trailing space, and the profile does not activate. The variable stays set until you close that window.
- **PowerShell**: the variable stays set until you close that terminal.

To make it permanent on Linux or macOS, add `export ENABLE_MAVEN_LOCAL_PROFILE=true` to `~/.bashrc` or `~/.zshrc`.

### In IntelliJ IDEA

Either restart the IDE after setting the user variable, or add `ENABLE_MAVEN_LOCAL_PROFILE=true` under **Environment variables** in the Maven run configuration. The **Maven** tool window also lets you tick the `local` profile by hand.

### Running the tests while the variable is set

With the profile active, `mvn test` prints `Tests are skipped.` Disable the profile for that command:

```shell
mvn test -P '!local'
```

The quotes stop Bash and PowerShell from interpreting `!`. In cmd, write it without quotes: `mvn test -P !local`.

Do the same for builds meant to be shared or deployed (`mvn package -P '!local'`), so the jar is built and tested like in CI.

## Configuration

`application.yml` reads everything from environment variables. The `local` profile overrides them with Azurite and WireMock values.

| Variable | Required | Default | Purpose |
|---|---|---|---|
| `QUEUE01_NAME` | yes | | Inbound queue name |
| `QUEUE01_CONNECTION_STRING` | yes* | | Inbound queue connection string |
| `QUEUE02_NAME` | yes | | Failed-message queue name |
| `QUEUE02_CONNECTION_STRING` | yes* | | Failed-message queue connection string |
| `ENCRYPTION_KEY` | yes* | | Base64 of 32 bytes (AES-256 key) that encrypts the document and card numbers sent to Kafka. A secret: generate it with `openssl rand -base64 32`. The app fails at startup if it is missing (from both the variable and Key Vault) or not 32 bytes. The `local` profile has a public, development-only key |
| `API_PROCESOR_URL` | yes | | Base URL of API Procesor |
| `API_PROCESOR_CHANNEL_ID` | yes | | Value sent in `X-Channel-Id` on every call |
| `AUTH_SERVER_URL` | yes | | Base URL of the auth server (`POST /oauth2/token`) |
| `AUTH_CLIENT_ID` | yes | | OAuth client id |
| `AUTH_CLIENT_SECRET` | yes* | | OAuth client secret |
| `AUTH_SCOPE` | yes | | Scope requested with the token |
| `AUTH_REFRESH_BEFORE_EXPIRY` | no | `60s` | How long before expiry the token is replaced (4 min for a 5-min token) |
| `AUTH_REFRESH_CHECK_INTERVAL` | no | `15s` | How often the scheduler checks whether a refresh is due |
| `AUTH_FAILURE_BACKOFF` | no | `5s` | After a failed token request, how long callers fail fast before calling the auth server again |
| `KAFKA_TOPIC` | no | `processed-records` | Topic of the Kafka mock |
| `WORKER_CONCURRENCY` | no | `16` | Messages processed in parallel per instance |
| `WORKER_BATCH_SIZE` | no | `16` | Messages fetched per receive (Azure maximum: 32) |
| `WORKER_VISIBILITY_TIMEOUT` | no | `60s` | Time a received message stays hidden. Must exceed the worst-case processing time |
| `WORKER_EMPTY_QUEUE_BACKOFF` | no | `2s` | Pause when the queue is empty or a receive fails |
| `WORKER_MAX_DELIVERY_ATTEMPTS` | no | `5` | Deliveries before a failing message is diverted to `queue02` |
| `WORKER_SHUTDOWN_GRACE_PERIOD` | no | `20s` | Time in-flight messages get to finish on shutdown |
| `WORKER_POLLER_STALL_TIMEOUT` | no | `5m` | Liveness fails after this long without a finished poll |
| `MANAGEMENT_PORT` | no | `9000` | Port of the health probes: `/q/health/live`, `/q/health/ready` |
| `KEY_VAULT_URL` | no | empty | Azure Key Vault URL. When set, the four secrets are read from the vault at startup. Empty disables it |
| `KEY_VAULT_SECRET_NAMES` | no | the four secret names | Comma-separated Key Vault secret names to read |

\* Optional when Azure Key Vault supplies the value (`QUEUE01_CONNECTION_STRING`, `QUEUE02_CONNECTION_STRING`, `ENCRYPTION_KEY` and `AUTH_CLIENT_SECRET`): an environment variable wins, otherwise the secret comes from Key Vault. See [docs/azure-key-vault.md](docs/azure-key-vault.md).

## Project structure

The code follows clean (hexagonal) architecture: dependencies point inward, and only `infrastructure` knows about Azure, REST or Quarkus specifics.

```
src/main/java/pe/aravello/
├── domain/                     Pure Java, no framework imports
│   ├── model/                  MessageContext, CustomerRecord, ProcessedRecordEvent, ProcessingOutcome
│   └── exception/
├── application/
│   ├── port/in/                Use case contracts (ProcessMessageUseCase)
│   ├── port/out/               Contracts for the outside world (RecordParser, ProcessorGateway, FieldEncryptor, EventPublisher, FailedMessagePublisher)
│   └── service/                Use case: parse, API Procesor, encrypt, Kafka; failures go to queue02 (retry policy)
└── infrastructure/
    ├── config/                 Worker tuning (@ConfigMapping)
    │   └── keyvault/           Config source that reads secrets from Azure Key Vault
    ├── health/                 Liveness and readiness checks of the consumer
    ├── logging/                MDC binding for log correlation
    ├── rest/
    │   ├── apiprocesor/        ProcessorGateway adapter (headers, Bearer token)
    │   └── auth/               Auth server client, AccessTokenCache, scheduled refresh job
    ├── parsing/                RecordParser adapter: pipe-delimited row to CustomerRecord
    ├── security/               FieldEncryptor adapter: AES-256-GCM
    ├── messaging/kafka/        EventPublisher adapter (mock: logs only)
    └── messaging/azure/
        ├── AzureQueueClient        Base client: receive, delete, send
        ├── AzureQueueProperties    Base config: name, connection-string
        ├── AzureQueueConsumer      Polling daemon for queue01
        ├── AzureQueueFailedMessagePublisher   FailedMessagePublisher adapter on queue02
        ├── queue01/                Queue01Properties + Queue01Client
        └── queue02/                Queue02Properties + Queue02Client

src/main/resources/openapi/api-procesor-v1.yaml   OpenAPI contract of API Procesor
target/generated-sources/open-api/                Generated client (build output, never edited)
```

### Adding a queue

Each queue has its own typed client, so injection needs no CDI qualifiers. To add `queue03`:

1. Create the package `infrastructure/messaging/azure/queue03/`.
2. Add `Queue03Properties extends AzureQueueProperties` with `@ConfigMapping(prefix = "app.azure.storage.queues.queue03")`.
3. Add `Queue03Client extends AzureQueueClient`, annotated `@Singleton`, with a constructor `(Queue03Properties, HttpClient)` that calls `super`.
4. Add the `app.azure.storage.queues.queue03` block (`name`, `connection-string`) to `application.yml`.
5. Inject `Queue03Client` where it is needed.

## Tests and build

If the [Maven local profile](#maven-local-profile) is active, add `-P '!local'` to these commands, or tests are skipped.

```shell
mvn test                                  # unit tests + JaCoCo report in target/site/jacoco/index.html
mvn test -Dtest=AzureQueueConsumerTest    # a single test class
mvn package                               # target/quarkus-app/quarkus-run.jar
java -jar target/quarkus-app/quarkus-run.jar
```

Use `mvn test`, not `mvn surefire:test`. Mockito runs as a Java agent whose path is resolved earlier in the Maven lifecycle, and running surefire alone skips that step.

## Documentation

- [docs/local-azurite.md](docs/local-azurite.md): local Azurite setup, configuration values and queue clients (Storage Explorer, Azure CLI, VS Code).
- [docs/api-procesor-client.md](docs/api-procesor-client.md): the generated API Procesor client, header sources, the shared Bearer token and its scheduled refresh.
- [docs/azure-queue-consumer.md](docs/azure-queue-consumer.md): how the consumer works, the cases it covers, and its trade-offs.
- [docs/capacity-planning.md](docs/capacity-planning.md): how to size pods, tune concurrency, compute replicas and configure KEDA autoscaling on queue length.
- [docs/azure-key-vault.md](docs/azure-key-vault.md): reading the secrets from Azure Key Vault on AKS (workload identity), loading them, failures and rotation.
- [docs/environment-variables.md](docs/environment-variables.md): the environment variables the app reads, the `.env.example` contract, local `.env` and the AKS ConfigMap.
- [docs/mock-queue.md](docs/mock-queue.md): the `mock-queue` profile, which replaces both queues with an HTTP endpoint so the flow runs without Azure.
- [docs/load-testing.md](docs/load-testing.md): local load test with a backlog of thousands of messages and a slow API Procesor stub, and what it can and cannot measure.
