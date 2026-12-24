# poc-azure-queue

> Versión en inglés: [README.md](README.md)

Prueba de concepto y estructura de referencia para un worker asíncrono con Quarkus que consume y produce mensajes entre colas.

El worker es un daemon (no expone ninguna API HTTP). Por cada mensaje de `queue01`:

1. Interpreta el mensaje, una sola fila de campos separados por `|`, como un registro (id de cliente, número de documento, número de tarjeta). Los campos extra al final se ignoran.
2. Llama a API Procesor (`POST /api/v1/processes/{processId}` con el registro como body, query param, headers y un token Bearer).
3. Arma el evento y lo envía a Kafka (por ahora, un adaptador mock que solo registra logs). Antes se cifran el número de documento y el de tarjeta (AES-256-GCM); el evento nunca los lleva en texto plano. Cada valor es `v1:` + Base64(IV de 12 bytes + texto cifrado + tag de 16 bytes), con el nombre del campo (`documentNumber`, `cardNumber`) como datos autenticados adicionales (AAD): un consumidor descifra con la clave y ese mismo nombre de campo, y un valor movido a otro campo no se puede descifrar.
4. Elimina el mensaje original de `queue01`, solo después de enviar el evento.

`queue02` es la cola de mensajes fallidos: cuando un mensaje no se puede procesar (una fila que no se puede interpretar, de inmediato; cualquier otro fallo, tras `WORKER_MAX_DELIVERY_ATTEMPTS` entregas), su texto original se guarda ahí sin cambios para que otro flujo lo atienda. Si todo sale bien, no se escribe nada en `queue02`. El flujo que lee `queue02` debe ser idempotente: un mensaje puede llegar ahí después de haber llegado a API Procesor o a Kafka (por ejemplo, Kafka falló en el último intento, o el borrado falló tras un éxito y la reentrega supera el límite).

El cliente REST se genera a partir de un contrato OpenAPI, y un token Bearer por pod se renueva en segundo plano. Consulta [docs/api-procesor-client.es.md](docs/api-procesor-client.es.md).

La entrega es at-least-once (al menos una vez) y el worker está diseñado para ejecutarse como varias réplicas en paralelo (1.5 GiB de RAM y 2 CPU por pod). Consulta [docs/azure-queue-consumer.es.md](docs/azure-queue-consumer.es.md) para ver cómo funciona el consumidor.

## Stack tecnológico

- Java 21, Quarkus 3.33, Maven
- Azure Storage Queue con el SDK oficial de Azure (`azure-storage-queue`), sobre el cliente HTTP del JDK
- Quarkus REST Client, con el cliente generado desde OpenAPI por `quarkus-openapi-generator` (línea LTS), y Quarkus Scheduler
- Kafka detrás de un puerto, por ahora con un adaptador mock
- Lombok, JBoss Logging
- WireMock (dev service) para simular API Procesor y el servidor de autenticación en local
- JUnit 5, Mockito y JaCoCo para las pruebas unitarias

## Requisitos

- JDK 21 o superior y Maven 3.9 o superior. El proyecto no tiene Maven wrapper.
- Node.js 22 o superior, para ejecutar Azurite, el emulador de Azure Storage.
- Azure CLI, para crear colas y enviar mensajes de prueba.

Ninguno necesita permisos de administrador: Node.js y Azure CLI tienen paquetes ZIP portables oficiales. Consulta [Herramientas sin permisos de administrador](docs/local-azurite.es.md#herramientas-sin-permisos-de-administrador). Docker Compose es una alternativa para Azurite solo si Docker Desktop ya está instalado.

## Ejecutar en local

Guía completa, opciones y solución de problemas: [docs/local-azurite.es.md](docs/local-azurite.es.md). Los comandos de abajo son para cmd; la guía también muestra las versiones para Git Bash y PowerShell.

**1. Instala e inicia Azurite** en la carpeta `.azurite` del proyecto (ignorada por git; bórrala para empezar de cero):

```bat
npm install --prefix .azurite azurite@3.38.0
.azurite\node_modules\.bin\azurite-queue --location .azurite\data --queuePort 10001 --skipApiVersionCheck
```

**2. Crea las colas** desde una segunda terminal:

```bat
set AZURE_STORAGE_CONNECTION_STRING=DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;
az storage queue create -n queue01 --only-show-errors
az storage queue create -n queue02 --only-show-errors
```

**3. Inicia la aplicación** con el perfil `local`. Apunta a Azurite e inicia los stubs de WireMock (API Procesor y servidor de autenticación) en el puerto 8089. Define `ENABLE_MAVEN_LOCAL_PROFILE=true` en la misma línea para habilitar el [perfil local de Maven](#perfil-local-de-maven) (recomendado), y pasa `-Dquarkus.profile=local`: el perfil de Maven por sí solo inicia `local,mock-queue`, que reemplaza las colas por un endpoint HTTP y no usa Azurite ([docs/mock-queue.es.md](docs/mock-queue.es.md)). PowerShell necesita el argumento `-D` entre comillas:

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

Sin él, selecciona el perfil de Quarkus manualmente:

```shell
mvn quarkus:dev -Dquarkus.profile=local
```

**4. Prueba el flujo** en la terminal donde está definida `AZURE_STORAGE_CONNECTION_STRING`. Un mensaje es una fila con los campos separados por `|`: la primera es válida, la segunda tiene solo dos campos. Usa comillas dobles (cmd no tiene comillas simples):

```bat
az storage message put -q queue01 --content "CUST-001|12345678|4111111111111111" --only-show-errors
az storage message put -q queue01 --content "CUST-001|12345678" --only-show-errors
az storage message peek -q queue02 --only-show-errors --query "[].content" -o tsv
```

El último comando imprime `CUST-001|12345678`: la fila inválida llegó a `queue02` sin cambios, mientras que la válida no escribió nada ahí. El log de la aplicación muestra cada paso de la fila válida con el mismo `messageId`, incluido el mock de Kafka. Los números de documento y de tarjeta aparecen cifrados (`v1:...`), nunca en texto plano:

```
DEBUG [pe.ar.ap.se.ProcessMessageService] (queue01-worker-0) [messageId=2ca5aa47-...] Processing message, attempt 1
INFO  [pe.ar.in.me.ka.MockKafkaEventPublisher] (queue01-worker-0) [messageId=2ca5aa47-...] [mock] Kafka record sent to topic processed-records, key <correlationId>: {"processId":"2ca5aa47-...","status":"PROCESSED","message":"hello world","customerId":"CUST-001","encryptedDocumentNumber":"v1:...","encryptedCardNumber":"v1:...",...}
INFO  [pe.ar.ap.se.ProcessMessageService] (queue01-worker-0) [messageId=2ca5aa47-...] Message processed with status PROCESSED and sent to Kafka
```

**5. Revisa las sondas de salud** en el puerto de administración (`curl` viene incluido en Windows 10 y posteriores):

```shell
curl localhost:9000/q/health/live
curl localhost:9000/q/health/ready
```

Ambas devuelven `"status": "UP"`; el readiness lista dos checks, el consumidor y `api-procesor-token` (hay un token Bearer utilizable en caché). Detén Azurite y, en unos 30 segundos, el readiness pasa a `DOWN` mientras el liveness sigue en `UP`: una caída de Azure no es motivo para reiniciar el pod. El [diseño del consumidor](docs/azure-queue-consumer.es.md#37-sondas-de-salud-status) explica por qué.

## Perfil local de Maven

El `pom.xml` tiene un perfil de Maven llamado `local` para el desarrollo diario. Cuando está activo:

| Configuración | Efecto |
|---|---|
| `quarkus.profile=local,mock-queue` | Quarkus inicia con `application-local.yml` (stubs de WireMock) más [`mock-queue`](docs/mock-queue.es.md): un endpoint HTTP reemplaza las colas, por lo que `mvn quarkus:dev` no necesita flags adicionales ni Azurite. Agrega `-Dquarkus.profile=local` para usar Azurite |
| `skipTests=true`, `jacoco.skip=true` | Las pruebas unitarias y el reporte de cobertura se omiten en cualquier comando de Maven |
| `quarkus.test.continuous-testing=disabled` | El modo dev no prepara las pruebas continuas |
| `quarkus.analytics.disabled=true` | Sin aviso ni envío de analíticas de build de Quarkus |
| `quarkus.*.devservices.enabled=false` | Todo Dev Service que inicia contenedores está desactivado: Docker Compose, Kubernetes, HashiCorp Vault, Kafka, AMQP, RabbitMQ, Pulsar, Apicurio Registry, Azure Blob, bases de datos, MongoDB, Redis, Infinispan, Elasticsearch, Keycloak y el stack de observabilidad |
| `quarkus.wiremock.devservices.enabled=true` | El Dev Service de WireMock se mantiene activo: corre dentro del mismo proceso, sin Docker, y simula API Procesor y el servidor de autenticación |

Los Dev Services se desactivan uno por uno a propósito. El interruptor global `quarkus.devservices.enabled=false` sería más corto, pero también apaga WireMock, incluso cuando WireMock está habilitado explícitamente. Las claves de extensiones que no están en el proyecto son inofensivas, así que el perfil sigue funcionando cuando se agrega alguna de ellas.

Límite conocido: mientras algún Dev Service esté habilitado (aquí WireMock), Quarkus igualmente sondea el runtime de contenedores al arrancar, lo que se ve como líneas de `Testcontainers` y `Docker` en el log. Cuesta aproximadamente un segundo y no inicia ningún contenedor.

### Activación

El perfil se activa automáticamente cuando la variable de entorno **`ENABLE_MAVEN_LOCAL_PROFILE`** vale `true`. Mantenla en mayúsculas: Maven en Windows convierte a mayúsculas los nombres de las variables de entorno antes de compararlos.

También puedes activarlo para un solo comando sin la variable:

```shell
mvn quarkus:dev -Plocal
```

### Definir la variable en Windows

**De forma permanente, para tu usuario** (sin permisos de administrador). Abre una terminal nueva después: las terminales ya abiertas, y los IDE iniciados antes del cambio, no la ven.

```powershell
# PowerShell
[Environment]::SetEnvironmentVariable('ENABLE_MAVEN_LOCAL_PROFILE', 'true', 'User')
```

```bat
:: cmd
setx ENABLE_MAVEN_LOCAL_PROFILE true
```

O con la interfaz gráfica: menú Inicio → *Edit environment variables for your account* → **User variables** → **New** → nombre `ENABLE_MAVEN_LOCAL_PROFILE`, valor `true`.

Para eliminarla:

```powershell
[Environment]::SetEnvironmentVariable('ENABLE_MAVEN_LOCAL_PROFILE', $null, 'User')
```

### Definir la variable desde la línea de comandos

Defínela en la misma línea que el comando de Maven:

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

- **Git Bash, Linux, macOS**: la variable aplica solo a ese comando.
- **cmd**: escribe `&&` justo después de `true`, sin espacio. `set ENABLE_MAVEN_LOCAL_PROFILE=true && mvn quarkus:dev` guarda `true ` con un espacio al final, y el perfil no se activa. La variable queda definida hasta que cierres esa ventana.
- **PowerShell**: la variable queda definida hasta que cierres esa terminal.

Para hacerla permanente en Linux o macOS, agrega `export ENABLE_MAVEN_LOCAL_PROFILE=true` a `~/.bashrc` o `~/.zshrc`.

### En IntelliJ IDEA

Reinicia el IDE después de definir la variable de usuario, o agrega `ENABLE_MAVEN_LOCAL_PROFILE=true` en **Environment variables** en la configuración de ejecución de Maven. La ventana de herramientas **Maven** también permite marcar el perfil `local` manualmente.

### Ejecutar las pruebas con la variable definida

Con el perfil activo, `mvn test` imprime `Tests are skipped.` Desactiva el perfil para ese comando:

```shell
mvn test -P '!local'
```

Las comillas evitan que Bash y PowerShell interpreten `!`. En cmd, escríbelo sin comillas: `mvn test -P !local`.

Haz lo mismo para los builds que se vayan a compartir o desplegar (`mvn package -P '!local'`), de modo que el jar se construya y se pruebe igual que en CI.

## Configuración

`application.yml` lee todo desde variables de entorno. El perfil `local` las sobrescribe con valores de Azurite y WireMock.

| Variable | Obligatoria | Valor por defecto | Propósito |
|---|---|---|---|
| `QUEUE01_NAME` | sí | | Nombre de la cola de entrada |
| `QUEUE01_CONNECTION_STRING` | sí* | | Cadena de conexión de la cola de entrada |
| `QUEUE02_NAME` | sí | | Nombre de la cola de mensajes fallidos |
| `QUEUE02_CONNECTION_STRING` | sí* | | Cadena de conexión de la cola de mensajes fallidos |
| `ENCRYPTION_KEY` | sí* | | Base64 de 32 bytes (clave AES-256) que cifra los números de documento y de tarjeta enviados a Kafka. Es un secreto: genérala con `openssl rand -base64 32`. La aplicación falla al iniciar si falta (tanto en la variable como en Key Vault) o no mide 32 bytes. El perfil `local` tiene una clave pública, solo para desarrollo |
| `API_PROCESOR_URL` | sí | | URL base de API Procesor |
| `API_PROCESOR_CHANNEL_ID` | sí | | Valor enviado en `X-Channel-Id` en cada llamada |
| `AUTH_SERVER_URL` | sí | | URL base del servidor de autenticación (`POST /oauth2/token`) |
| `AUTH_CLIENT_ID` | sí | | Client id de OAuth |
| `AUTH_CLIENT_SECRET` | sí* | | Client secret de OAuth |
| `AUTH_SCOPE` | sí | | Scope que se pide junto con el token |
| `AUTH_REFRESH_BEFORE_EXPIRY` | no | `60s` | Cuánto antes de expirar se reemplaza el token (4 min para un token de 5 min) |
| `AUTH_REFRESH_CHECK_INTERVAL` | no | `15s` | Cada cuánto el scheduler revisa si toca renovar |
| `AUTH_FAILURE_BACKOFF` | no | `5s` | Tras una solicitud de token fallida, cuánto tiempo fallan rápido los llamadores antes de volver a llamar al servidor de autenticación |
| `KAFKA_TOPIC` | no | `processed-records` | Tópico del mock de Kafka |
| `WORKER_CONCURRENCY` | no | `16` | Mensajes procesados en paralelo por instancia |
| `WORKER_BATCH_SIZE` | no | `16` | Mensajes obtenidos por recepción (máximo de Azure: 32) |
| `WORKER_VISIBILITY_TIMEOUT` | no | `60s` | Tiempo que un mensaje recibido permanece oculto. Debe superar el tiempo de procesamiento en el peor caso |
| `WORKER_EMPTY_QUEUE_BACKOFF` | no | `2s` | Pausa cuando la cola está vacía o falla una recepción |
| `WORKER_MAX_DELIVERY_ATTEMPTS` | no | `5` | Entregas antes de desviar un mensaje que falla a `queue02` |
| `WORKER_SHUTDOWN_GRACE_PERIOD` | no | `20s` | Tiempo que tienen los mensajes en proceso para terminar al apagar |
| `WORKER_POLLER_STALL_TIMEOUT` | no | `5m` | El liveness falla tras este tiempo sin un poll terminado |
| `MANAGEMENT_PORT` | no | `9000` | Puerto de las sondas de salud: `/q/health/live`, `/q/health/ready` |
| `KEY_VAULT_URL` | no | vacío | URL de Azure Key Vault. Si está definida, los cuatro secretos se leen del vault al iniciar. Vacía lo desactiva |
| `KEY_VAULT_SECRET_NAMES` | no | los cuatro nombres de secretos | Nombres de secretos de Key Vault a leer, separados por comas |

\* Opcional cuando Azure Key Vault aporta el valor (`QUEUE01_CONNECTION_STRING`, `QUEUE02_CONNECTION_STRING`, `ENCRYPTION_KEY` y `AUTH_CLIENT_SECRET`): una variable de entorno tiene prioridad; si no existe, el secreto sale de Key Vault. Consulta [docs/azure-key-vault.es.md](docs/azure-key-vault.es.md).

## Estructura del proyecto

El código sigue la arquitectura limpia (hexagonal): las dependencias apuntan hacia adentro y solo `infrastructure` conoce los detalles de Azure, REST o Quarkus.

```
src/main/java/pe/aravello/
├── domain/                     Java puro, sin imports de frameworks
│   ├── model/                  MessageContext, CustomerRecord, ProcessedRecordEvent, ProcessingOutcome
│   └── exception/
├── application/
│   ├── port/in/                Contratos de casos de uso (ProcessMessageUseCase)
│   ├── port/out/               Contratos con el mundo exterior (RecordParser, ProcessorGateway, FieldEncryptor, EventPublisher, FailedMessagePublisher)
│   └── service/                Caso de uso: interpretar, API Procesor, cifrar, Kafka; los fallos van a queue02 (política de reintentos)
└── infrastructure/
    ├── config/                 Ajuste del worker (@ConfigMapping)
    │   └── keyvault/           Fuente de configuración que lee secretos de Azure Key Vault
    ├── health/                 Checks de liveness y readiness del consumidor
    ├── logging/                Vinculación de MDC para correlación de logs
    ├── rest/
    │   ├── apiprocesor/        Adaptador de ProcessorGateway (headers, token Bearer)
    │   └── auth/               Cliente del servidor de autenticación, AccessTokenCache, job de renovación
    ├── parsing/                Adaptador de RecordParser: fila separada por | a CustomerRecord
    ├── security/               Adaptador de FieldEncryptor: AES-256-GCM
    ├── messaging/kafka/        Adaptador de EventPublisher (mock: solo logs)
    └── messaging/azure/
        ├── AzureQueueClient        Cliente base: recibir, eliminar, enviar
        ├── AzureQueueProperties    Configuración base: name, connection-string
        ├── AzureQueueConsumer      Daemon de polling para queue01
        ├── AzureQueueFailedMessagePublisher   Adaptador de FailedMessagePublisher sobre queue02
        ├── queue01/                Queue01Properties + Queue01Client
        └── queue02/                Queue02Properties + Queue02Client

src/main/resources/openapi/api-procesor-v1.yaml   Contrato OpenAPI de API Procesor
target/generated-sources/open-api/                Cliente generado (salida del build, nunca se edita)
```

### Agregar una cola

Cada cola tiene su propio cliente tipado, por lo que la inyección no necesita qualifiers de CDI. Para agregar `queue03`:

1. Crea el paquete `infrastructure/messaging/azure/queue03/`.
2. Agrega `Queue03Properties extends AzureQueueProperties` con `@ConfigMapping(prefix = "app.azure.storage.queues.queue03")`.
3. Agrega `Queue03Client extends AzureQueueClient`, anotado con `@Singleton`, con un constructor `(Queue03Properties, HttpClient)` que llame a `super`.
4. Agrega el bloque `app.azure.storage.queues.queue03` (`name`, `connection-string`) a `application.yml`.
5. Inyecta `Queue03Client` donde se necesite.

## Pruebas y build

Si el [perfil local de Maven](#perfil-local-de-maven) está activo, agrega `-P '!local'` a estos comandos, o las pruebas se omitirán.

```shell
mvn test                                  # unit tests + JaCoCo report in target/site/jacoco/index.html
mvn test -Dtest=AzureQueueConsumerTest    # a single test class
mvn package                               # target/quarkus-app/quarkus-run.jar
java -jar target/quarkus-app/quarkus-run.jar
```

Usa `mvn test`, no `mvn surefire:test`. Mockito se ejecuta como Java agent cuya ruta se resuelve antes en el ciclo de vida de Maven, y ejecutar surefire solo omite ese paso.

## Documentación

- [docs/local-azurite.es.md](docs/local-azurite.es.md): configuración local de Azurite, valores de configuración y clientes de colas (Storage Explorer, Azure CLI, VS Code).
- [docs/api-procesor-client.es.md](docs/api-procesor-client.es.md): el cliente generado de API Procesor, el origen de cada header, el token Bearer compartido y su renovación programada.
- [docs/azure-queue-consumer.es.md](docs/azure-queue-consumer.es.md): cómo funciona el consumidor, los casos que cubre y sus compromisos (trade-offs).
- [docs/capacity-planning.es.md](docs/capacity-planning.es.md): cómo dimensionar pods, ajustar la concurrencia, calcular réplicas y configurar el autoescalado con KEDA según el largo de la cola.
- [docs/azure-key-vault.es.md](docs/azure-key-vault.es.md): lectura de los secretos desde Azure Key Vault en AKS (workload identity), su carga, fallos y rotación.
- [docs/environment-variables.es.md](docs/environment-variables.es.md): las variables de entorno que lee la app, el contrato `.env.example`, el `.env` local y el ConfigMap de AKS.
- [docs/mock-queue.es.md](docs/mock-queue.es.md): el perfil `mock-queue`, que reemplaza las dos colas por un endpoint HTTP para que el flujo corra sin Azure.
- [docs/load-testing.es.md](docs/load-testing.es.md): prueba de carga local con miles de mensajes acumulados y un stub lento de API Procesor, y qué puede y qué no puede medir.
