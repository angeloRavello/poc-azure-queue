# Running Azure Storage Queue locally with Azurite

> Spanish version: [local-azurite.es.md](local-azurite.es.md)

[Azurite](https://github.com/Azure/Azurite) is Microsoft's official emulator for Azure Storage. This project only needs its **queue** service, which listens on port **10001**.

There is no in-process Java emulator for Azure Storage Queue. Azurite runs as a separate process, installed with Node.js in a local folder of the project (option 1) or from Docker (option 2). Both expose the same endpoint, so the application configuration is identical.

All commands in this guide were validated in **cmd** and **Git Bash** on Windows. Where the syntax differs, both versions are shown.

## Tools without admin rights

Every tool below has a portable or per-user option, so none of them needs administrator rights or a package manager that corporate policies may block.

| Tool | Needed for | Portable / per-user option |
|---|---|---|
| Node.js 22 or later | Running Azurite (option 1) | ZIP from nodejs.org, extracted to a user folder |
| Azure CLI | Creating queues, sending and reading messages | Official ZIP package (preview), extracted to a user folder |
| Azure Storage Explorer (optional) | Browsing queues with a GUI | Official installer in **Install for me only** mode |
| Docker Desktop | Option 2 only | **Requires admin rights to install**. Skip it if you do not have them |

### Node.js (portable ZIP)

1. Download the Windows 64-bit ZIP of Node.js 22 LTS from <https://nodejs.org/dist/latest-v22.x/> (file `node-v22.x.y-win-x64.zip`). Azurite 3.38 requires Node.js 22 or later.
2. Extract it to a user folder, for example `%USERPROFILE%\tools\node-v22.24.0-win-x64`.
3. Add that folder to your PATH (see [Adding a folder to PATH](#adding-a-folder-to-path)).
4. Open a new terminal and check: `node --version` and `npm --version`.

### Azure CLI (portable ZIP)

1. Download the ZIP package (available since version 2.57.0, 64-bit only). The URL pattern is `https://azcliprod.blob.core.windows.net/zip/azure-cli-<version>-x64.zip`, for example <https://azcliprod.blob.core.windows.net/zip/azure-cli-2.76.0-x64.zip>.
2. Extract it to a user folder, for example `%USERPROFILE%\tools\azure-cli`.
3. Add `%USERPROFILE%\tools\azure-cli\bin` to your PATH.
4. Open a new terminal and check: `az version`.

Microsoft still labels the ZIP package as preview. It was validated for every command in this guide.

### Adding a folder to PATH

**Permanently, for your user** (no admin rights): Start menu → *Edit environment variables for your account* → under **User variables** select `Path` → **Edit** → **New** → paste the folder → **OK**. Open a new terminal afterwards.

Avoid `setx PATH "...;%PATH%"`: it copies the system PATH into your user PATH and truncates the value at 1024 characters.

**For the current terminal only:**

```bat
:: cmd
set PATH=%USERPROFILE%\tools\node-v22.24.0-win-x64;%USERPROFILE%\tools\azure-cli\bin;%PATH%
```

```shell
# Git Bash
export PATH="$HOME/tools/node-v22.24.0-win-x64:$HOME/tools/azure-cli/bin:$PATH"
```

## Azurite connection string

Every Azurite installation uses the same development account. Its name and key are public and only work against the emulator:

```
DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;
```

- The Azure SDK for Java (this application) also accepts the shortcut `UseDevelopmentStorage=true`.
- The Azure CLI does **not** accept the shortcut. It fails with `Connection string missing required connection details`, so always give it the explicit string above.

The CLI reads the connection string from the `AZURE_STORAGE_CONNECTION_STRING` environment variable. Set it once per terminal and every `az storage` command below works without `--connection-string`:

```bat
:: cmd (no quotes around the value)
set AZURE_STORAGE_CONNECTION_STRING=DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;
```

```shell
# Git Bash
export AZURE_STORAGE_CONNECTION_STRING='DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;'
```

```powershell
# PowerShell
$env:AZURE_STORAGE_CONNECTION_STRING = 'DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;'
```

## Option 1: Node.js, installed in a local folder (recommended)

Azurite is installed inside the project, in the `.azurite` folder (ignored by git), together with its data. Nothing is installed globally. **If anything goes wrong, stop Azurite, delete the folder and start again from step 1.**

```
.azurite/
├── node_modules/     Azurite and its dependencies
├── data/             Queues and messages
├── package.json      Created by npm
└── package-lock.json
```

### 1. Install Azurite into `.azurite`

From the repository root:

```shell
npm install --prefix .azurite azurite@3.38.0
```

It takes about a minute. The same command works in cmd, PowerShell and Git Bash.

### 2. Start Azurite

```bat
:: cmd
.azurite\node_modules\.bin\azurite-queue --location .azurite\data --queuePort 10001 --skipApiVersionCheck
```

```shell
# Git Bash
./.azurite/node_modules/.bin/azurite-queue --location .azurite/data --queuePort 10001 --skipApiVersionCheck
```

```powershell
# PowerShell: call the .cmd launcher; the .ps1 one may be blocked by the execution policy
.\.azurite\node_modules\.bin\azurite-queue.cmd --location .azurite\data --queuePort 10001 --skipApiVersionCheck
```

- `azurite-queue` starts only the queue service.
- `--location .azurite\data` keeps the data inside the same folder.
- `--skipApiVersionCheck` prevents `The API version ... is not supported by Azurite` errors when the Azure SDK is newer than the emulator.

Leave the terminal open. Azurite is ready when it prints `Azurite Queue service successfully listens on http://127.0.0.1:10001`. Stop it with `Ctrl+C`.

### 3. Create the queues

Azurite starts empty, and the application does not create queues. In a second terminal, with `AZURE_STORAGE_CONNECTION_STRING` set (see above):

```shell
az storage queue create -n queue01 --only-show-errors
az storage queue create -n queue02 --only-show-errors
```

Both commands must print `"created": true`. The queues persist in `.azurite\data` across restarts.

### Start again from scratch

Stop Azurite (`Ctrl+C`) first; Windows does not let you delete files it is using. Then, from the repository root:

| Shell | Delete everything (Azurite and data) | Delete only queues and messages |
|---|---|---|
| cmd | `rmdir /s /q .azurite` | `rmdir /s /q .azurite\data` |
| Git Bash | `rm -rf .azurite` | `rm -rf .azurite/data` |
| PowerShell | `Remove-Item -Recurse -Force .azurite` | `Remove-Item -Recurse -Force .azurite\data` |

After deleting everything, repeat steps 1 to 3. After deleting only the data, repeat steps 2 and 3.

## Option 2: Docker Compose

Only if Docker Desktop (or another Docker engine with Compose v2) is already installed and running. Installing Docker Desktop on Windows requires admin rights.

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

```shell
docker compose down        # stop, keep messages
docker compose down -v     # stop and delete all data (start from scratch)
```

## Configure the application

Both options expose the queue endpoint at `http://127.0.0.1:10001/devstoreaccount1`. The `local` profile (`src/main/resources/application-local.yml`) is already configured for it:

| Property | Value |
|---|---|
| `app.azure.storage.queues.queue01.name` | `queue01` |
| `app.azure.storage.queues.queue01.connection-string` | `UseDevelopmentStorage=true` |
| `app.azure.storage.queues.queue02.name` | `queue02` |
| `app.azure.storage.queues.queue02.connection-string` | `UseDevelopmentStorage=true` |

To run with the default profile instead, set the environment variables used by `application.yml`:

```
QUEUE01_NAME=queue01
QUEUE01_CONNECTION_STRING=UseDevelopmentStorage=true
QUEUE02_NAME=queue02
QUEUE02_CONNECTION_STRING=UseDevelopmentStorage=true
ENCRYPTION_KEY=<base64 of 32 bytes, e.g. from: openssl rand -base64 32>
```

## Run and try the flow

```shell
mvn quarkus:dev -Dquarkus.profile=local
```

With the Maven `local` profile, set the variable on the same line and keep `-Dquarkus.profile=local`; without it the Maven profile starts `local,mock-queue`, which does not use Azurite (see the README for cmd and PowerShell):

```shell
ENABLE_MAVEN_LOCAL_PROFILE=true mvn quarkus:dev -Dquarkus.profile=local
```

The `local` profile also starts WireMock stubs of API Procesor and the auth server on port 8089, so no other service is needed.

Send a valid row to `queue01`, peek `queue02`, then send an invalid row (two fields instead of three) and peek again (works in cmd and Git Bash; the fields are separated by `|`):

```shell
az storage message put -q queue01 --content "CUST-001|12345678|4111111111111111" --only-show-errors
az storage message peek -q queue02 --only-show-errors --query "[].content" -o tsv
az storage message put -q queue01 --content "CUST-001|12345678" --only-show-errors
az storage message peek -q queue02 --only-show-errors --query "[].content" -o tsv
```

For the valid row the application logs `Message processed with status PROCESSED and sent to Kafka` and the `[mock] Kafka record sent to topic ...` line, with the document and card numbers encrypted; `queue02` stays empty, so the first `peek` prints nothing. The invalid row is diverted: the application logs `Message diverted to the failed-message queue: invalid message: ...` and the last `peek` prints `CUST-001|12345678`, the original text unchanged. `queue02` only receives failed messages. See [api-procesor-client.md](api-procesor-client.md).

## Clients

Three ways to inspect and manage the local queues, from most visual to most scriptable.

### Client 1: Azure Storage Explorer (GUI)

Microsoft's free desktop app for Azure Storage. It supports Azurite natively and covers queues, blobs and tables.

#### Install without admin rights

1. Download the Windows installer from <https://azure.microsoft.com/products/storage/storage-explorer/>.
2. Run it. When the setup asks for the install mode, choose **Install for me only**. The app installs under your user profile, so no admin rights are needed.

Current versions require 64-bit Windows.

#### Connect to Azurite

1. Start Azurite first. Storage Explorer does not start it for you.
2. In the left tree, open **Local & Attached → Storage Accounts → Emulator (Default Ports) → Queues**.

If that node is missing, click **Connect** (plug icon), choose **Local storage emulator**, keep the default ports and finish the wizard.

#### What you can do

Select a queue to see its messages. From the toolbar you can add a message, view a message's content and dequeue count, dequeue the first message, and clear the queue. Right-click **Queues** to create or delete queues.

### Client 2: Azure CLI (`az storage`)

Best for scripts and quick checks from the terminal. Every command below was verified against Azurite 3.38 with Azure CLI 2.76, both in cmd and in Git Bash. They assume `AZURE_STORAGE_CONNECTION_STRING` is set (see [Azurite connection string](#azurite-connection-string)).

The commands use double quotes, which work in both cmd and Bash. In PowerShell, quoting rules for native commands differ, especially for JSON content; prefer cmd or Git Bash for these commands.

#### Queues

| Task | Command |
|---|---|
| Create a queue | `az storage queue create -n queue01 --only-show-errors` |
| List queues | `az storage queue list --only-show-errors --query "[].name" -o tsv` |
| Check that a queue exists | `az storage queue exists -n queue01 --only-show-errors -o tsv` |
| Delete a queue | `az storage queue delete -n queue01 --only-show-errors` |

#### Messages

| Task | Command |
|---|---|
| Send a message | `az storage message put -q queue01 --content "CUST-001\|12345678\|4111111111111111" --only-show-errors` |
| Send a message that stays hidden for 30 s and expires in 1 h | `az storage message put -q queue01 --content "CUST-002\|87654321\|4111111111111111" --visibility-timeout 30 --time-to-live 3600 --only-show-errors` |
| Look at up to 32 visible messages without consuming them | `az storage message peek -q queue01 --num-messages 32 --only-show-errors --query "[].{id:id,dequeueCount:dequeueCount,content:content}" -o table` |
| Count visible messages (maximum 32) | `az storage message peek -q queue01 --num-messages 32 --only-show-errors --query "length(@)" -o tsv` |
| Receive a message and hide it for 60 s (what the consumer does) | `az storage message get -q queue01 --visibility-timeout 60 --only-show-errors -o json` |
| Delete all messages | `az storage message clear -q queue01 --only-show-errors` |

`peek` never changes the queue: `dequeueCount` stays the same and no `popReceipt` is returned. `get` increments `dequeueCount` and returns the `popReceipt` that `update` and `delete` need.

There is no command for the exact number of messages: `az storage queue metadata show` returns only user metadata. Use the `peek` count above (it stops at 32 and ignores hidden messages) or Storage Explorer.

#### Delete, update or release a received message

`update` and `delete` need the `id` and `popReceipt` returned by `get`. Every `update` returns a **new** `popReceipt`; the previous one stops working.

In **cmd** (typed in the terminal; inside a `.cmd` or `.bat` file, write `%%a` and `%%b` instead of `%a` and `%b`):

```bat
:: Receive one message and keep its id and popReceipt
for /f "tokens=1,2" %a in ('az storage message get -q queue01 --visibility-timeout 60 --only-show-errors --query "[0].{id:id,pop:popReceipt}" -o tsv') do set "ID=%a" & set "POP=%b"

:: Make it visible again immediately (simulates a failed attempt)
az storage message update -q queue01 --id %ID% --pop-receipt %POP% --visibility-timeout 0 --only-show-errors

:: Or keep it hidden and capture the new popReceipt
for /f %a in ('az storage message update -q queue01 --id %ID% --pop-receipt %POP% --visibility-timeout 60 --only-show-errors --query popReceipt -o tsv') do set "POP=%a"

:: Delete it for good (what the consumer does after a successful process)
az storage message delete -q queue01 --id %ID% --pop-receipt %POP% --only-show-errors
```

In **Git Bash**:

```shell
# Receive one message and keep its id and popReceipt
read -r ID POP < <(az storage message get -q queue01 --visibility-timeout 60 --only-show-errors \
  --query "[0].{id:id,pop:popReceipt}" -o tsv | tr -d '\r')

# Make it visible again immediately (simulates a failed attempt)
az storage message update -q queue01 --id "$ID" --pop-receipt "$POP" --visibility-timeout 0 --only-show-errors

# Or keep it hidden and capture the new popReceipt
POP=$(az storage message update -q queue01 --id "$ID" --pop-receipt "$POP" \
  --visibility-timeout 60 --only-show-errors --query popReceipt -o tsv | tr -d '\r')

# Delete it for good (what the consumer does after a successful process)
az storage message delete -q queue01 --id "$ID" --pop-receipt "$POP" --only-show-errors
```

Two details matter in Git Bash on Windows:

- Query an object (`{id:id,pop:popReceipt}`), not a list. With `-o tsv` a list prints one value per line and `read` only gets the first one.
- `az` on Windows ends lines with `\r\n`. Without `tr -d '\r'` the `popReceipt` keeps a trailing `\r`, the request signature no longer matches, and Azurite answers `Authentication failure`. cmd's `for /f` drops the `\r` by itself.

### Client 3: VS Code Azure Storage extension

If you work in VS Code, Microsoft's [Azure Storage extension](https://marketplace.visualstudio.com/items?itemName=ms-azuretools.vscode-azurestorage) (`ms-azuretools.vscode-azurestorage`) can browse the emulator from the editor. Open the Azure view and go to **Workspace → Attached Storage Accounts → Local Emulator**, or use **Attach Storage Account → Attach to a local emulator** with the default ports.

This option was not verified for this project. Use Storage Explorer or the CLI if the extension does not show the queues.

IntelliJ is not listed because the storage browser in Azure Toolkit for IntelliJ is deprecated. From IntelliJ, use Storage Explorer or the CLI.
