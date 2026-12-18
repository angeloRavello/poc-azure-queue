# poc-azure-queue

Proof of concept and reference structure for an asynchronous Quarkus worker that consumes and produces messages across queues.

The worker is a daemon (it exposes no HTTP API). For every message in `queue01` it:

1. Calls the greeting REST API (`POST /api/v1/greetings/{messageId}` with body, query param and headers).
2. Publishes the JSON response to `queue02`.
3. Deletes the original message from `queue01`, only after the publish succeeds.

Delivery is at-least-once and the worker is designed to run as several replicas in parallel (1.5 GiB RAM and 2 CPUs per pod). See [docs/azure-queue-consumer.md](docs/azure-queue-consumer.md) for how the consumer works.

## Tech stack

- Java 21, Quarkus 3.33, Maven
- Azure Storage Queue with the official Azure SDK (`azure-storage-queue`), on the JDK HTTP client
- Quarkus REST Client, Lombok, JBoss Logging
- WireMock (dev service) to stub the greeting API locally
- JUnit 5, Mockito and JaCoCo for unit tests

## Requirements

- JDK 21 or later and Maven 3.9 or later. The project has no Maven wrapper.
- Azurite, the Azure Storage emulator, through **one** of:
  - Node.js 22 or later (no admin rights needed), or
  - Docker Desktop with Compose.
- Azure CLI, to create queues and send test messages. Alternatives are described in [docs/local-azurite.md](docs/local-azurite.md#clients).

## Run locally

Full guide, options and troubleshooting: [docs/local-azurite.md](docs/local-azurite.md).

**1. Start Azurite with the queues created.** With Docker:

```shell
docker compose up -d
```

Or with npm, then create the queues from a second terminal:

```shell
npx -y -p azurite@3.38.0 azurite-queue --location ./.azurite --queuePort 10001 --skipApiVersionCheck
```

```shell
export AZURE_STORAGE_CONNECTION_STRING='DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;'
az storage queue create -n queue01 --only-show-errors
az storage queue create -n queue02 --only-show-errors
```

**2. Start the application** with the `local` profile. It points to Azurite and starts the WireMock stub on port 8089:

```shell
mvn quarkus:dev -Dquarkus.profile=local
```

**3. Try the flow.** With `AZURE_STORAGE_CONNECTION_STRING` set as above:

```shell
az storage message put -q queue01 --content '{"name":"world"}' --only-show-errors
az storage message peek -q queue02 --only-show-errors --query '[].content' -o tsv
```

The second command prints `{"message":"hello world"}`. The application log shows every step with the same `messageId`:

```
DEBUG [pe.ar.ap.se.ProcessMessageService] (queue01-worker-0) [messageId=2ca5aa47-...] Processing message, attempt 1
DEBUG [pe.ar.in.re.GreetingRestAdapter] (queue01-worker-0) [messageId=2ca5aa47-...] Greeting service responded: {"message":"hello world"}
INFO  [pe.ar.ap.se.ProcessMessageService] (queue01-worker-0) [messageId=2ca5aa47-...] Message processed and forwarded
```

## Configuration

`application.yml` reads everything from environment variables. The `local` profile overrides them with Azurite and WireMock values.

| Variable | Required | Default | Purpose |
|---|---|---|---|
| `QUEUE01_NAME` | yes | | Inbound queue name |
| `QUEUE01_CONNECTION_STRING` | yes | | Inbound queue connection string |
| `QUEUE02_NAME` | yes | | Outbound queue name |
| `QUEUE02_CONNECTION_STRING` | yes | | Outbound queue connection string |
| `GREETING_API_URL` | yes | | Base URL of the greeting API |
| `WORKER_CONCURRENCY` | no | `16` | Messages processed in parallel per instance |
| `WORKER_BATCH_SIZE` | no | `16` | Messages fetched per receive (Azure maximum: 32) |
| `WORKER_VISIBILITY_TIMEOUT` | no | `60s` | Time a received message stays hidden. Must exceed the worst-case processing time |
| `WORKER_EMPTY_QUEUE_BACKOFF` | no | `2s` | Pause when the queue is empty or a receive fails |
| `WORKER_MAX_DELIVERY_ATTEMPTS` | no | `5` | Deliveries before a message is discarded as poison |
| `WORKER_SHUTDOWN_GRACE_PERIOD` | no | `20s` | Time in-flight messages get to finish on shutdown |

## Project structure

The code follows clean (hexagonal) architecture: dependencies point inward, and only `infrastructure` knows about Azure, REST or Quarkus specifics.

```
src/main/java/pe/aravello/
├── domain/                     Pure Java, no framework imports
│   ├── model/                  MessageContext: immutable message data passed through the whole flow
│   └── exception/
├── application/
│   ├── port/in/                Use case contracts (ProcessMessageUseCase)
│   ├── port/out/               Contracts for the outside world (GreetingGateway, MessagePublisher)
│   └── service/                Use case implementation: REST call, then publish
└── infrastructure/
    ├── config/                 Worker tuning (@ConfigMapping)
    ├── logging/                MDC binding for log correlation
    ├── rest/                   REST client and its GreetingGateway adapter
    └── messaging/azure/
        ├── AzureQueueClient        Base client: receive, delete, send
        ├── AzureQueueProperties    Base config: name, connection-string
        ├── AzureQueueConsumer      Polling daemon for queue01
        ├── AzureQueueMessagePublisher   MessagePublisher adapter on queue02
        ├── queue01/                Queue01Properties + Queue01Client
        └── queue02/                Queue02Properties + Queue02Client
```

### Adding a queue

Each queue has its own typed client, so injection needs no CDI qualifiers. To add `queue03`:

1. Create the package `infrastructure/messaging/azure/queue03/`.
2. Add `Queue03Properties extends AzureQueueProperties` with `@ConfigMapping(prefix = "azure.storage.queues.queue03")`.
3. Add `Queue03Client extends AzureQueueClient`, annotated `@Singleton`, with a constructor `(Queue03Properties, HttpClient)` that calls `super`.
4. Add the `azure.storage.queues.queue03` block (`name`, `connection-string`) to `application.yml`.
5. Inject `Queue03Client` where it is needed.

## Tests and build

```shell
mvn test                                  # unit tests + JaCoCo report in target/site/jacoco/index.html
mvn test -Dtest=AzureQueueConsumerTest    # a single test class
mvn package                               # target/quarkus-app/quarkus-run.jar
java -jar target/quarkus-app/quarkus-run.jar
```

Use `mvn test`, not `mvn surefire:test`. Mockito runs as a Java agent whose path is resolved earlier in the Maven lifecycle, and running surefire alone skips that step.

## Documentation

- [docs/local-azurite.md](docs/local-azurite.md): local Azurite setup, configuration values and queue clients (Storage Explorer, Azure CLI, VS Code).
- [docs/azure-queue-consumer.md](docs/azure-queue-consumer.md): how the consumer works, the cases it covers, and its trade-offs.
- [docs/capacity-planning.md](docs/capacity-planning.md): how to size pods, tune concurrency, compute replicas and configure KEDA autoscaling on queue length.
