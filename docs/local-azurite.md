# Running Azure Storage Queue locally with Azurite

[Azurite](https://github.com/Azure/Azurite) is Microsoft's official emulator for Azure Storage. This project only needs its **queue** service, which listens on port **10001**.

There is no in-process Java emulator for Azure Storage Queue. Azurite runs as a separate process, either from npm (option 1) or from Docker (option 2). Both options expose the same endpoint, so the application configuration is identical.

## Azurite connection string

Every Azurite installation uses the same development account. Its name and key are public and only work against the emulator:

```
DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;
```

- The Azure SDK for Java (this application) also accepts the shortcut `UseDevelopmentStorage=true`.
- The Azure CLI does **not** accept the shortcut. It fails with `Connection string missing required connection details`, so always give it the explicit string above.

The CLI reads the connection string from the `AZURE_STORAGE_CONNECTION_STRING` environment variable. Set it once per terminal and every `az storage` command below works without `--connection-string`:

```shell
# Bash / Git Bash
export AZURE_STORAGE_CONNECTION_STRING='DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;'
```

```powershell
# PowerShell
$env:AZURE_STORAGE_CONNECTION_STRING = 'DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;'
```

## Option 1: npm (no Docker, no admin rights)

### Requirements

- Node.js **22 or later** (required by Azurite 3.38). If Node is not installed, a per-user version manager avoids admin rights, for example `mise use -g node@22`.
- One of the [clients](#clients) to create the queues.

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

Leave the terminal open. Azurite is ready when it prints `Azurite Queue service successfully listens on http://127.0.0.1:10001`.

### 2. Create the queues

Azurite starts empty, and the application does not create queues. In a second terminal, with `AZURE_STORAGE_CONNECTION_STRING` set:

```shell
az storage queue create --name queue01 --only-show-errors
az storage queue create --name queue02 --only-show-errors
```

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

With the Maven `local` profile active (environment variable `PE_ARAVELLO_POC_AZURE_QUEUE_LOCAL_DEV=true`, see the README), plain `mvn quarkus:dev` is enough.

The `local` profile also starts a WireMock stub of the greeting API on port 8089, so no other service is needed.

Send a message to `queue01`:

```shell
az storage message put --queue-name queue01 --content '{"name":"world"}' --only-show-errors
```

The application logs `Message processed and forwarded`. Read the result from `queue02`:

```shell
az storage message peek --queue-name queue02 --only-show-errors --query '[].content' -o tsv
```

The output is the greeting API response: `{"message":"hello world"}`.

## Clients

Three ways to inspect and manage the local queues, from most visual to most scriptable.

### Client 1: Azure Storage Explorer (GUI)

Microsoft's free desktop app for Azure Storage. It supports Azurite natively and covers queues, blobs and tables.

#### Install without admin rights

With winget, scoped to the current user:

```shell
winget install --id Microsoft.Azure.StorageExplorer -e --scope user
```

Or download the installer from <https://azure.microsoft.com/products/storage/storage-explorer/> and, when the setup asks for the install mode, choose **Install for me only**. Either way the app installs under your user profile, so no admin rights are needed. Current versions require 64-bit Windows.

If winget reports that no installer matches the `user` scope, use the manual installer.

#### Connect to Azurite

1. Start Azurite first. Storage Explorer does not start it for you.
2. In the left tree, open **Local & Attached → Storage Accounts → Emulator (Default Ports) → Queues**.

If that node is missing, click **Connect** (plug icon), choose **Local storage emulator**, keep the default ports and finish the wizard.

#### What you can do

Select a queue to see its messages. From the toolbar you can add a message, view a message's content and dequeue count, dequeue the first message, and clear the queue. Right-click **Queues** to create or delete queues.

### Client 2: Azure CLI (`az storage`)

Best for scripts and quick checks from the terminal. Every command below was verified against Azurite 3.38 with Azure CLI 2.76. They assume `AZURE_STORAGE_CONNECTION_STRING` is set (see [Azurite connection string](#azurite-connection-string)).

#### Queues

| Task | Command |
|---|---|
| Create a queue | `az storage queue create -n queue01 --only-show-errors` |
| List queues | `az storage queue list --only-show-errors --query '[].name' -o tsv` |
| Check that a queue exists | `az storage queue exists -n queue01 --only-show-errors -o tsv` |
| Delete a queue | `az storage queue delete -n queue01 --only-show-errors` |

#### Messages

| Task | Command |
|---|---|
| Send a message | `az storage message put -q queue01 --content '{"name":"world"}' --only-show-errors` |
| Send a message that stays hidden for 30 s and expires in 1 h | `az storage message put -q queue01 --content '{"name":"later"}' --visibility-timeout 30 --time-to-live 3600 --only-show-errors` |
| Look at up to 32 visible messages without consuming them | `az storage message peek -q queue01 --num-messages 32 --only-show-errors --query '[].{id:id,dequeueCount:dequeueCount,content:content}' -o table` |
| Count visible messages (maximum 32) | `az storage message peek -q queue01 --num-messages 32 --only-show-errors --query 'length(@)' -o tsv` |
| Receive a message and hide it for 60 s (what the consumer does) | `az storage message get -q queue01 --visibility-timeout 60 --only-show-errors -o json` |
| Delete all messages | `az storage message clear -q queue01 --only-show-errors` |

`peek` never changes the queue: `dequeueCount` stays the same and no `popReceipt` is returned. `get` increments `dequeueCount` and returns the `popReceipt` that `update` and `delete` need.

There is no command for the exact number of messages: `az storage queue metadata show` returns only user metadata. Use the `peek` count above (it stops at 32 and ignores hidden messages) or Storage Explorer.

#### Delete, update or release a received message

`update` and `delete` need the `id` and `popReceipt` returned by `get`. Every `update` returns a **new** `popReceipt`; the previous one stops working.

```shell
# Receive one message and keep its id and popReceipt
read -r ID POP < <(az storage message get -q queue01 --visibility-timeout 60 --only-show-errors \
  --query '[0].{id:id,pop:popReceipt}' -o tsv | tr -d '\r')

# Make it visible again immediately (simulates a failed attempt)
az storage message update -q queue01 --id "$ID" --pop-receipt "$POP" --visibility-timeout 0 --only-show-errors

# Or replace its content and keep it hidden, capturing the new popReceipt
POP=$(az storage message update -q queue01 --id "$ID" --pop-receipt "$POP" --content 'updated' \
  --visibility-timeout 60 --only-show-errors --query popReceipt -o tsv | tr -d '\r')

# Delete it for good (what the consumer does after a successful process)
az storage message delete -q queue01 --id "$ID" --pop-receipt "$POP" --only-show-errors
```

Two shell details matter on Windows:

- Query an object (`{id:id,pop:popReceipt}`), not a list. With `-o tsv` a list prints one value per line and `read` only gets the first one.
- `az` on Windows ends lines with `\r\n`. Without `tr -d '\r'` the `popReceipt` keeps a trailing `\r`, the request signature no longer matches, and Azurite answers `Authentication failure`.

### Client 3: VS Code Azure Storage extension

If you work in VS Code, Microsoft's [Azure Storage extension](https://marketplace.visualstudio.com/items?itemName=ms-azuretools.vscode-azurestorage) (`ms-azuretools.vscode-azurestorage`) can browse the emulator from the editor. Open the Azure view and go to **Workspace → Attached Storage Accounts → Local Emulator**, or use **Attach Storage Account → Attach to a local emulator** with the default ports.

This option was not verified for this project. Use Storage Explorer or the CLI if the extension does not show the queues.

IntelliJ is not listed because the storage browser in Azure Toolkit for IntelliJ is deprecated. From IntelliJ, use Storage Explorer or the CLI.
