# Variables de entorno: el contrato con la infraestructura

> Versión en inglés: [environment-variables.md](environment-variables.md)

La app lee su configuración de variables de entorno que provee la infraestructura donde se despliega. `src/main/resources/application.yml` referencia cada una (`${QUEUE01_NAME}`) y `.env.example`, en la raíz del repositorio, las lista todas, así queda claro qué debe proveer la infraestructura.

## 1. Cómo se comportan las variables de entorno

- **Pertenecen al proceso.** Las define quien inicia el proceso (Kubernetes, una terminal, el IDE) y desaparecen cuando el proceso termina. La app no las carga ni las descarga, y Java no puede cambiar su propio entorno (`System.getenv()` es de solo lectura).
- **`application.yml` es la referencia.** Una variable sin valor por defecto, como `${QUEUE01_NAME}`, es obligatoria: si falta o está vacía, el inicio falla con `SRCFG00011 Could not expand value QUEUE01_NAME ...`. Fallar al iniciar es intencional.
- **Precedencia** (gana la mayor): propiedades del sistema (400), variables de entorno (300), el archivo `.env` del directorio de trabajo (295), `application.yml` (255).

## 2. El archivo `.env.example`

Créalo en la raíz del repositorio con el contenido de abajo y haz commit. Solo lleva valores de ejemplo, nunca secretos reales. Cuando una propiedad de `application.yml` gane o pierda una variable, actualiza este archivo en el mismo commit.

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

## 3. Ejecución local: cópialo a `.env`

Quarkus lee un archivo `.env` del directorio de trabajo en cualquier modo de ejecución, así que una copia en la raíz del repositorio reemplaza exportar las variables a mano:

```shell
cp .env.example .env          # Git Bash
copy .env.example .env        # cmd
```

Después completa tus valores. `.env` está ignorado por git y debe seguir así: lleva secretos reales. Las variables de entorno reales igual tienen prioridad sobre él.

Para las ejecuciones locales habituales no lo necesitas: el perfil `local` (`application-local.yml`) ya define todos los valores para Azurite y los stubs de WireMock. `.env` sirve cuando ejecutas con el perfil por defecto contra servicios reales, por ejemplo una cuenta de almacenamiento de desarrollo.

## 4. En AKS: ConfigMap y Key Vault

La infraestructura provee las variables cuando el pod inicia, y desaparecen con el pod:

- **Valores no secretos** en un ConfigMap, cargado con `envFrom`.
- **Secretos** (`ENCRYPTION_KEY`, `AUTH_CLIENT_SECRET`, `QUEUE01_CONNECTION_STRING`, `QUEUE02_CONNECTION_STRING`) desde Azure Key Vault, nunca en el ConfigMap. Consulta [azure-key-vault.es.md](azure-key-vault.es.md).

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

Las variables opcionales se pueden omitir: `application.yml` tiene sus valores por defecto.
