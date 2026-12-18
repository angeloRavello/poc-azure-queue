# Running Azure Storage Queue locally with Azurite

[Azurite](https://github.com/Azure/Azurite) is Microsoft's official emulator for Azure Storage. This project only needs its **queue** service, which listens on port **10001**.

There is no in-process Java emulator for Azure Storage Queue. Azurite runs as a separate process, either from npm (option 1) or from Docker (option 2). Both options expose the same endpoint, so the application configuration is identical.

## Option 1: npm (no Docker, no admin rights)

### Requirements

- Node.js **22 or later** (required by Azurite 3.38). If Node is not installed, a per-user version manager avoids admin rights, for example `mise use -g node@22`.
- Azure CLI, only to create the queues. [Azure Storage Explorer](https://azure.microsoft.com/products/storage/storage-explorer/) works as a GUI alternative.

### 1. Start Azurite

Run it without a global install (`-p` matters: without it, npx starts the full emulator with Blob and Table too):

```shell
npx -y -p azurite@3.38.0 azurite-queue --location ./.azurite --queuePort 10001 --skipApiVersionCheck
```

Or install it once and reuse it:

```shell
npm install -g azurite@3.38.0
azurite-queue --location ./.azurite --queuePort 10001 --skipApiVersionCheck
```

- `--location ./.azurite` keeps the emulator data in a folder ignored by git. Delete the folder to start from scratch.
- `--skipApiVersionCheck` prevents `The API version ... is not supported by Azurite` errors when the Azure SDK is newer than the emulator.

Leave the terminal open. Azurite is ready when it prints `Azurite Queue service is successfully listening at http://127.0.0.1:10001`.

### 2. Create the queues

Azurite starts empty, and the application does not create queues. In a second terminal, define the explicit Azurite connection string. The Azure CLI does **not** accept the `UseDevelopmentStorage=true` shortcut (it fails with `Connection string missing required connection details`):

```shell
export AZURITE_CS='DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;'

az storage queue create --name queue01 --connection-string "$AZURITE_CS" --only-show-errors
az storage queue create --name queue02 --connection-string "$AZURITE_CS" --only-show-errors
```

In PowerShell, set the variable with `$env:AZURITE_CS = '...'` and use `$env:AZURITE_CS` in the commands.

Both commands must print `"created": true`. The queues persist in `./.azurite` across restarts.

## Option 2: Docker Compose

### Requirements

- Docker Desktop (or another Docker engine with Compose v2), running.

### 1. Start Azurite and create the queues

From the repository root:

```shell
docker compose up -d
```

This starts two services from `compose.yaml`:

| Service | What it does |
|---|---|
| `azurite` | Queue emulator on `localhost:10001`. Data lives in the `azurite-data` volume. |
| `azurite-init` | One-shot job that creates `queue01` and `queue02`, then exits. |

The first run downloads the Azure CLI image (about 1 GB), so `azurite-init` can take a while. Check that it finished:

```shell
docker compose logs azurite-init
```

It must show `Queue queue01 ready` and `Queue queue02 ready`.

### Useful commands

```shell
docker compose down        # stop, keep messages
docker compose down -v     # stop and delete all data
```

## Configure the application

Both options expose the queue endpoint at `http://127.0.0.1:10001/devstoreaccount1`. The `local` profile (`src/main/resources/application-local.yml`) is already configured for it:

| Property | Value |
|---|---|
| `azure.storage.queues.queue01.name` | `queue01` |
| `azure.storage.queues.queue01.connection-string` | `UseDevelopmentStorage=true` |
| `azure.storage.queues.queue02.name` | `queue02` |
| `azure.storage.queues.queue02.connection-string` | `UseDevelopmentStorage=true` |

`UseDevelopmentStorage=true` is a shortcut that the Azure SDK for Java expands to the Azurite development account. Tools that do not accept it, such as the Azure CLI, need the explicit connection string (`$AZURITE_CS` above):

```
DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;
```

The account name and key are the same for every Azurite installation. They are public and only work against the emulator.

To run with the default profile instead, set the environment variables used by `application.yml`:

```shell
QUEUE01_NAME=queue01
QUEUE01_CONNECTION_STRING=UseDevelopmentStorage=true
QUEUE02_NAME=queue02
QUEUE02_CONNECTION_STRING=UseDevelopmentStorage=true
```

## Run and try the flow

```shell
mvn quarkus:dev -Dquarkus.profile=local
```

The `local` profile also starts a WireMock stub of the greeting API on port 8089, so no other service is needed.

Send a message to `queue01`:

```shell
az storage message put --queue-name queue01 --content '{"name":"world"}' --connection-string "$AZURITE_CS" --only-show-errors
```

The application logs `Message processed and forwarded`. Read the result from `queue02`:

```shell
az storage message peek --queue-name queue02 --connection-string "$AZURITE_CS" --only-show-errors --query '[].content' -o tsv
```

The message `content` is the greeting API response: `{"message":"hello world"}`.
