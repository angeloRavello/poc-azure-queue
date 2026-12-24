# Environment variables: the contract with the infrastructure

> Spanish version: [environment-variables.es.md](environment-variables.es.md)

The app reads its settings from environment variables that the infrastructure provides where it is deployed. `src/main/resources/application.yml` references each one (`${QUEUE01_NAME}`), and `.env.example` at the repository root lists them all, so it is clear what the infrastructure must supply.

## 1. How environment variables behave

- **They belong to the process.** Whoever starts the process (Kubernetes, a shell, the IDE) sets them, and they disappear when the process ends. The app neither loads nor unloads them, and Java cannot change its own environment (`System.getenv()` is read-only).
- **`application.yml` is the reference.** A variable without a default, such as `${QUEUE01_NAME}`, is required: if it is missing or empty, startup fails with `SRCFG00011 Could not expand value QUEUE01_NAME ...`. Failing at startup is intended.
- **Precedence** (higher wins): system properties (400), environment variables (300), the `.env` file in the working directory (295), `application.yml` (255).

## 2. The `.env.example` file

Create it at the repository root with the content below and commit it. It holds example values only, never real secrets. When a property in `application.yml` gains or loses a variable, update this file in the same commit.

```dotenv
# Environment variables read by src/main/resources/application.yml.
# Contract between the app and the infrastructure: every variable the app reads is listed here.
# Never put real secrets in this file. Empty values count as missing: the app refuses to start.

# --- Required -----------------------------------------------------------------------------------

# API Procesor (REST client generated from openapi/api-procesor-v1.yaml)
API_PROCESOR_URL=https://api-procesor.example.com
# Sent as the X-Channel-Id header
API_PROCESOR_CHANNEL_ID=WORKER

# Auth server, OAuth 2.0 client credentials
AUTH_SERVER_URL=https://auth.example.com
AUTH_CLIENT_ID=poc-azure-queue
AUTH_SCOPE=api-procesor.process

# Azure Storage Queues: queue01 is consumed, queue02 receives failed messages
QUEUE01_NAME=queue01
QUEUE02_NAME=queue02

# --- Secrets: required, from the environment or from Azure Key Vault ---------------------------
# Leave them empty when KEY_VAULT_URL is set; Key Vault supplies them.

# Base64 of 32 random bytes: openssl rand -base64 32
ENCRYPTION_KEY=
AUTH_CLIENT_SECRET=
QUEUE01_CONNECTION_STRING=
QUEUE02_CONNECTION_STRING=

# --- Azure Key Vault (optional) -----------------------------------------------------------------
# Empty disables it. On AKS the workload identity webhook also injects AZURE_CLIENT_ID,
# AZURE_TENANT_ID and AZURE_FEDERATED_TOKEN_FILE; do not set those by hand.
KEY_VAULT_URL=
# KEY_VAULT_SECRET_NAMES=encryption-key,auth-client-secret,queue01-connection-string,queue02-connection-string

# --- Optional, with the default shown -----------------------------------------------------------

# KAFKA_TOPIC=processed-records
# MANAGEMENT_PORT=9000

# AUTH_REFRESH_BEFORE_EXPIRY=60s
# AUTH_REFRESH_CHECK_INTERVAL=15s
# AUTH_FAILURE_BACKOFF=5s

# WORKER_CONCURRENCY=16
# WORKER_BATCH_SIZE=16
# WORKER_VISIBILITY_TIMEOUT=60s
# WORKER_EMPTY_QUEUE_BACKOFF=2s
# WORKER_MAX_DELIVERY_ATTEMPTS=5
# WORKER_SHUTDOWN_GRACE_PERIOD=20s
# WORKER_POLLER_STALL_TIMEOUT=5m
```

## 3. Local runs: copy it to `.env`

Quarkus reads a `.env` file from the working directory in every launch mode, so a copy at the repository root replaces exporting the variables by hand:

```shell
cp .env.example .env          # Git Bash
copy .env.example .env        # cmd
```

Then fill in your values. `.env` is git-ignored and must stay that way: it holds real secrets. Real environment variables still override it.

For the usual local runs you do not need it: the `local` profile (`application-local.yml`) already sets every value for Azurite and the WireMock stubs. `.env` is useful when you run with the default profile against real services, for example a development storage account.

## 4. On AKS: ConfigMap and Key Vault

The infrastructure provides the variables when the pod starts, and they go away with the pod:

- **Non-secret values** in a ConfigMap, loaded with `envFrom`.
- **Secrets** (`ENCRYPTION_KEY`, `AUTH_CLIENT_SECRET`, `QUEUE01_CONNECTION_STRING`, `QUEUE02_CONNECTION_STRING`) from Azure Key Vault, never in the ConfigMap. See [azure-key-vault.md](azure-key-vault.md).

```yaml
apiVersion: v1
kind: ConfigMap
metadata:
  name: poc-azure-queue-env
data:
  API_PROCESOR_URL: https://api-procesor.example.com
  API_PROCESOR_CHANNEL_ID: WORKER
  AUTH_SERVER_URL: https://auth.example.com
  AUTH_CLIENT_ID: poc-azure-queue
  AUTH_SCOPE: api-procesor.process
  QUEUE01_NAME: queue01
  QUEUE02_NAME: queue02
  KEY_VAULT_URL: https://<vault-name>.vault.azure.net
---
# In the Deployment, container spec:
envFrom:
  - configMapRef:
      name: poc-azure-queue-env
```

Optional variables can be left out: `application.yml` holds their defaults.
