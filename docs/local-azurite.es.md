# Ejecutar Azure Storage Queue en local con Azurite

> Versión en inglés: [local-azurite.md](local-azurite.md)

[Azurite](https://github.com/Azure/Azurite) es el emulador oficial de Microsoft para Azure Storage. Este proyecto solo necesita su servicio de **colas**, que escucha en el puerto **10001**.

No existe un emulador de Azure Storage Queue en Java que corra dentro del mismo proceso. Azurite se ejecuta como un proceso aparte, instalado con Node.js en una carpeta local del proyecto (opción 1) o desde Docker (opción 2). Ambas exponen el mismo endpoint, así que la configuración de la aplicación es idéntica.

Todos los comandos de esta guía se validaron en **cmd** y **Git Bash** en Windows. Donde la sintaxis difiere, se muestran ambas versiones.

## Herramientas sin permisos de administrador

Cada herramienta de abajo tiene una opción portable o por usuario, por lo que ninguna necesita permisos de administrador ni un gestor de paquetes que las políticas corporativas puedan bloquear.

| Herramienta | Para qué se necesita | Opción portable / por usuario |
|---|---|---|
| Node.js 22 o superior | Ejecutar Azurite (opción 1) | ZIP de nodejs.org, extraído en una carpeta de usuario |
| Azure CLI | Crear colas, enviar y leer mensajes | Paquete ZIP oficial (preview), extraído en una carpeta de usuario |
| Azure Storage Explorer (opcional) | Explorar las colas con una interfaz gráfica | Instalador oficial en modo **Install for me only** |
| Docker Desktop | Solo la opción 2 | **Requiere permisos de administrador para instalarse**. Omítelo si no los tienes |

### Node.js (ZIP portable)

1. Descarga el ZIP de Windows de 64 bits de Node.js 22 LTS desde <https://nodejs.org/dist/latest-v22.x/> (archivo `node-v22.x.y-win-x64.zip`). Azurite 3.38 requiere Node.js 22 o superior.
2. Extráelo en una carpeta de usuario, por ejemplo `%USERPROFILE%\tools\node-v22.24.0-win-x64`.
3. Agrega esa carpeta a tu PATH (consulta [Agregar una carpeta al PATH](#agregar-una-carpeta-al-path)).
4. Abre una terminal nueva y verifica: `node --version` y `npm --version`.

### Azure CLI (ZIP portable)

1. Descarga el paquete ZIP (disponible desde la versión 2.57.0, solo 64 bits). El patrón de la URL es `https://azcliprod.blob.core.windows.net/zip/azure-cli-<version>-x64.zip`, por ejemplo <https://azcliprod.blob.core.windows.net/zip/azure-cli-2.76.0-x64.zip>.
2. Extráelo en una carpeta de usuario, por ejemplo `%USERPROFILE%\tools\azure-cli`.
3. Agrega `%USERPROFILE%\tools\azure-cli\bin` a tu PATH.
4. Abre una terminal nueva y verifica: `az version`.

Microsoft todavía etiqueta el paquete ZIP como preview. Se validó con todos los comandos de esta guía.

### Agregar una carpeta al PATH

**De forma permanente, para tu usuario** (sin permisos de administrador): menú Inicio → *Edit environment variables for your account* → en **User variables** selecciona `Path` → **Edit** → **New** → pega la carpeta → **OK**. Abre una terminal nueva después.

Evita `setx PATH "...;%PATH%"`: copia el PATH del sistema dentro del PATH de tu usuario y trunca el valor a 1024 caracteres.

**Solo para la terminal actual:**

```bat
:: cmd
set PATH=%USERPROFILE%\tools\node-v22.24.0-win-x64;%USERPROFILE%\tools\azure-cli\bin;%PATH%
```

```shell
# Git Bash
export PATH="$HOME/tools/node-v22.24.0-win-x64:$HOME/tools/azure-cli/bin:$PATH"
```

## Cadena de conexión de Azurite

Toda instalación de Azurite usa la misma cuenta de desarrollo. Su nombre y su clave son públicos y solo funcionan contra el emulador:

```
DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;
```

- El SDK de Azure para Java (esta aplicación) también acepta el atajo `UseDevelopmentStorage=true`.
- Azure CLI **no** acepta el atajo. Falla con `Connection string missing required connection details`, así que siempre dale la cadena explícita de arriba.

La CLI lee la cadena de conexión de la variable de entorno `AZURE_STORAGE_CONNECTION_STRING`. Defínela una vez por terminal y todos los comandos `az storage` de abajo funcionan sin `--connection-string`:

```bat
:: cmd (sin comillas alrededor del valor)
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

## Opción 1: Node.js, instalado en una carpeta local (recomendado)

Azurite se instala dentro del proyecto, en la carpeta `.azurite` (ignorada por git), junto con sus datos. No se instala nada de forma global. **Si algo sale mal, detén Azurite, borra la carpeta y empieza de nuevo desde el paso 1.**

```
.azurite/
├── node_modules/     Azurite y sus dependencias
├── data/             Colas y mensajes
├── package.json      Creado por npm
└── package-lock.json
```

### 1. Instalar Azurite en `.azurite`

Desde la raíz del repositorio:

```shell
npm install --prefix .azurite azurite@3.38.0
```

Toma aproximadamente un minuto. El mismo comando funciona en cmd, PowerShell y Git Bash.

### 2. Iniciar Azurite

```bat
:: cmd
.azurite\node_modules\.bin\azurite-queue --location .azurite\data --queuePort 10001 --skipApiVersionCheck
```

```shell
# Git Bash
./.azurite/node_modules/.bin/azurite-queue --location .azurite/data --queuePort 10001 --skipApiVersionCheck
```

```powershell
# PowerShell: llama al launcher .cmd; el .ps1 puede estar bloqueado por la política de ejecución
.\.azurite\node_modules\.bin\azurite-queue.cmd --location .azurite\data --queuePort 10001 --skipApiVersionCheck
```

- `azurite-queue` inicia solo el servicio de colas.
- `--location .azurite\data` mantiene los datos dentro de la misma carpeta.
- `--skipApiVersionCheck` evita errores `The API version ... is not supported by Azurite` cuando el SDK de Azure es más nuevo que el emulador.

Deja la terminal abierta. Azurite está listo cuando imprime `Azurite Queue service successfully listens on http://127.0.0.1:10001`. Deténlo con `Ctrl+C`.

### 3. Crear las colas

Azurite inicia vacío y la aplicación no crea colas. En una segunda terminal, con `AZURE_STORAGE_CONNECTION_STRING` definida (ver arriba):

```shell
az storage queue create -n queue01 --only-show-errors
az storage queue create -n queue02 --only-show-errors
```

Ambos comandos deben imprimir `"created": true`. Las colas persisten en `.azurite\data` entre reinicios.

### Empezar de cero

Detén Azurite primero (`Ctrl+C`); Windows no permite borrar archivos que están en uso. Luego, desde la raíz del repositorio:

| Shell | Borrar todo (Azurite y datos) | Borrar solo colas y mensajes |
|---|---|---|
| cmd | `rmdir /s /q .azurite` | `rmdir /s /q .azurite\data` |
| Git Bash | `rm -rf .azurite` | `rm -rf .azurite/data` |
| PowerShell | `Remove-Item -Recurse -Force .azurite` | `Remove-Item -Recurse -Force .azurite\data` |

Después de borrar todo, repite los pasos 1 a 3. Después de borrar solo los datos, repite los pasos 2 y 3.

## Opción 2: Docker Compose

Solo si Docker Desktop (u otro motor de Docker con Compose v2) ya está instalado y en ejecución. Instalar Docker Desktop en Windows requiere permisos de administrador.

Desde la raíz del repositorio:

```shell
docker compose up -d
```

Esto inicia dos servicios definidos en `compose.yaml`:

| Servicio | Qué hace |
|---|---|
| `azurite` | Emulador de colas en `localhost:10001`. Los datos viven en el volumen `azurite-data`. |
| `azurite-init` | Job de una sola ejecución que crea `queue01` y `queue02`, y luego termina. |

La primera ejecución descarga la imagen de Azure CLI (alrededor de 1 GB), por lo que `azurite-init` puede tardar. Verifica que terminó:

```shell
docker compose logs azurite-init
```

Debe mostrar `Queue queue01 ready` y `Queue queue02 ready`.

```shell
docker compose down        # detener, conservar los mensajes
docker compose down -v     # detener y borrar todos los datos (empezar de cero)
```

## Configurar la aplicación

Ambas opciones exponen el endpoint de la cola en `http://127.0.0.1:10001/devstoreaccount1`. El perfil `local` (`src/main/resources/application-local.yml`) ya está configurado para eso:

| Propiedad | Valor |
|---|---|
| `app.azure.storage.queues.queue01.name` | `queue01` |
| `app.azure.storage.queues.queue01.connection-string` | `UseDevelopmentStorage=true` |
| `app.azure.storage.queues.queue02.name` | `queue02` |
| `app.azure.storage.queues.queue02.connection-string` | `UseDevelopmentStorage=true` |

Para ejecutar con el perfil por defecto, define las variables de entorno que usa `application.yml`:

```
QUEUE01_NAME=queue01
QUEUE01_CONNECTION_STRING=UseDevelopmentStorage=true
QUEUE02_NAME=queue02
QUEUE02_CONNECTION_STRING=UseDevelopmentStorage=true
ENCRYPTION_KEY=<base64 of 32 bytes, e.g. from: openssl rand -base64 32>
```

## Ejecutar y probar el flujo

```shell
mvn quarkus:dev -Dquarkus.profile=local
```

Con el perfil `local` de Maven, define la variable en la misma línea y mantén `-Dquarkus.profile=local`; sin él, el perfil de Maven inicia `local,mock-queue`, que no usa Azurite (consulta el README para cmd y PowerShell):

```shell
ENABLE_MAVEN_LOCAL_PROFILE=true mvn quarkus:dev -Dquarkus.profile=local
```

El perfil `local` también inicia stubs de WireMock de API Procesor y del servidor de autenticación en el puerto 8089, así que no se necesita ningún otro servicio.

Envía una fila válida a `queue01`, haz `peek` de `queue02`, luego envía una fila inválida (dos campos en lugar de tres) y haz `peek` otra vez (funciona en cmd y Git Bash; los campos se separan con `|`):

```shell
az storage message put -q queue01 --content "CUST-001|12345678|4111111111111111" --only-show-errors
az storage message peek -q queue02 --only-show-errors --query "[].content" -o tsv
az storage message put -q queue01 --content "CUST-001|12345678" --only-show-errors
az storage message peek -q queue02 --only-show-errors --query "[].content" -o tsv
```

Con la fila válida la aplicación registra `Message processed with status PROCESSED and sent to Kafka` y la línea `[mock] Kafka record sent to topic ...`, con los números de documento y de tarjeta cifrados; `queue02` sigue vacía, así que el primer `peek` no imprime nada. La fila inválida se desvía: la aplicación registra `Message diverted to the failed-message queue: invalid message: ...` y el último `peek` imprime `CUST-001|12345678`, el texto original sin cambios. `queue02` solo recibe mensajes fallidos. Consulta [api-procesor-client.es.md](api-procesor-client.es.md).

## Clientes

Tres formas de inspeccionar y administrar las colas locales, de la más visual a la más fácil de automatizar con scripts.

### Cliente 1: Azure Storage Explorer (interfaz gráfica)

Aplicación de escritorio gratuita de Microsoft para Azure Storage. Soporta Azurite de forma nativa y cubre colas, blobs y tablas.

#### Instalar sin permisos de administrador

1. Descarga el instalador de Windows desde <https://azure.microsoft.com/products/storage/storage-explorer/>.
2. Ejecútalo. Cuando el instalador pregunte el modo de instalación, elige **Install for me only**. La aplicación se instala en tu perfil de usuario, así que no se necesitan permisos de administrador.

Las versiones actuales requieren Windows de 64 bits.

#### Conectarse a Azurite

1. Inicia Azurite primero. Storage Explorer no lo inicia por ti.
2. En el árbol de la izquierda, abre **Local & Attached → Storage Accounts → Emulator (Default Ports) → Queues**.

Si ese nodo no aparece, haz clic en **Connect** (ícono de enchufe), elige **Local storage emulator**, deja los puertos por defecto y termina el asistente.

#### Qué puedes hacer

Selecciona una cola para ver sus mensajes. Desde la barra de herramientas puedes agregar un mensaje, ver el contenido de un mensaje y su contador de entregas (dequeue count), sacar de la cola el primer mensaje y vaciar la cola. Haz clic derecho en **Queues** para crear o eliminar colas.

### Cliente 2: Azure CLI (`az storage`)

Ideal para scripts y verificaciones rápidas desde la terminal. Cada comando de abajo se verificó contra Azurite 3.38 con Azure CLI 2.76, tanto en cmd como en Git Bash. Asumen que `AZURE_STORAGE_CONNECTION_STRING` está definida (consulta [Cadena de conexión de Azurite](#cadena-de-conexión-de-azurite)).

Los comandos usan comillas dobles, que funcionan tanto en cmd como en Bash. En PowerShell, las reglas de comillas para comandos nativos son distintas, sobre todo con contenido JSON; prefiere cmd o Git Bash para estos comandos.

#### Colas

| Tarea | Comando |
|---|---|
| Crear una cola | `az storage queue create -n queue01 --only-show-errors` |
| Listar colas | `az storage queue list --only-show-errors --query "[].name" -o tsv` |
| Verificar que una cola existe | `az storage queue exists -n queue01 --only-show-errors -o tsv` |
| Eliminar una cola | `az storage queue delete -n queue01 --only-show-errors` |

#### Mensajes

| Tarea | Comando |
|---|---|
| Enviar un mensaje | `az storage message put -q queue01 --content "CUST-001\|12345678\|4111111111111111" --only-show-errors` |
| Enviar un mensaje que permanece oculto 30 s y expira en 1 h | `az storage message put -q queue01 --content "CUST-002\|87654321\|4111111111111111" --visibility-timeout 30 --time-to-live 3600 --only-show-errors` |
| Ver hasta 32 mensajes visibles sin consumirlos | `az storage message peek -q queue01 --num-messages 32 --only-show-errors --query "[].{id:id,dequeueCount:dequeueCount,content:content}" -o table` |
| Contar mensajes visibles (máximo 32) | `az storage message peek -q queue01 --num-messages 32 --only-show-errors --query "length(@)" -o tsv` |
| Recibir un mensaje y ocultarlo 60 s (lo que hace el consumidor) | `az storage message get -q queue01 --visibility-timeout 60 --only-show-errors -o json` |
| Eliminar todos los mensajes | `az storage message clear -q queue01 --only-show-errors` |

`peek` nunca modifica la cola: `dequeueCount` se mantiene igual y no se devuelve ningún `popReceipt`. `get` incrementa `dequeueCount` y devuelve el `popReceipt` que necesitan `update` y `delete`.

No hay un comando para obtener el número exacto de mensajes: `az storage queue metadata show` devuelve solo metadatos de usuario. Usa el conteo con `peek` de arriba (se detiene en 32 e ignora los mensajes ocultos) o Storage Explorer.

#### Eliminar, actualizar o liberar un mensaje recibido

`update` y `delete` necesitan el `id` y el `popReceipt` que devuelve `get`. Cada `update` devuelve un `popReceipt` **nuevo**; el anterior deja de funcionar.

En **cmd** (escrito en la terminal; dentro de un archivo `.cmd` o `.bat`, escribe `%%a` y `%%b` en lugar de `%a` y `%b`):

```bat
:: Recibir un mensaje y guardar su id y popReceipt
for /f "tokens=1,2" %a in ('az storage message get -q queue01 --visibility-timeout 60 --only-show-errors --query "[0].{id:id,pop:popReceipt}" -o tsv') do set "ID=%a" & set "POP=%b"

:: Hacerlo visible de nuevo de inmediato (simula un intento fallido)
az storage message update -q queue01 --id %ID% --pop-receipt %POP% --visibility-timeout 0 --only-show-errors

:: O mantenerlo oculto y capturar el nuevo popReceipt
for /f %a in ('az storage message update -q queue01 --id %ID% --pop-receipt %POP% --visibility-timeout 60 --only-show-errors --query popReceipt -o tsv') do set "POP=%a"

:: Eliminarlo definitivamente (lo que hace el consumidor tras procesar con éxito)
az storage message delete -q queue01 --id %ID% --pop-receipt %POP% --only-show-errors
```

En **Git Bash**:

```shell
# Recibir un mensaje y guardar su id y popReceipt
read -r ID POP < <(az storage message get -q queue01 --visibility-timeout 60 --only-show-errors \
  --query "[0].{id:id,pop:popReceipt}" -o tsv | tr -d '\r')

# Hacerlo visible de nuevo de inmediato (simula un intento fallido)
az storage message update -q queue01 --id "$ID" --pop-receipt "$POP" --visibility-timeout 0 --only-show-errors

# O mantenerlo oculto y capturar el nuevo popReceipt
POP=$(az storage message update -q queue01 --id "$ID" --pop-receipt "$POP" \
  --visibility-timeout 60 --only-show-errors --query popReceipt -o tsv | tr -d '\r')

# Eliminarlo definitivamente (lo que hace el consumidor tras procesar con éxito)
az storage message delete -q queue01 --id "$ID" --pop-receipt "$POP" --only-show-errors
```

Dos detalles importan en Git Bash sobre Windows:

- Consulta un objeto (`{id:id,pop:popReceipt}`), no una lista. Con `-o tsv` una lista imprime un valor por línea y `read` solo obtiene el primero.
- `az` en Windows termina las líneas con `\r\n`. Sin `tr -d '\r'` el `popReceipt` conserva un `\r` al final, la firma de la solicitud ya no coincide y Azurite responde `Authentication failure`. El `for /f` de cmd descarta el `\r` por sí solo.

### Cliente 3: extensión Azure Storage de VS Code

Si trabajas en VS Code, la [extensión Azure Storage](https://marketplace.visualstudio.com/items?itemName=ms-azuretools.vscode-azurestorage) de Microsoft (`ms-azuretools.vscode-azurestorage`) puede explorar el emulador desde el editor. Abre la vista de Azure y ve a **Workspace → Attached Storage Accounts → Local Emulator**, o usa **Attach Storage Account → Attach to a local emulator** con los puertos por defecto.

Esta opción no se verificó para este proyecto. Usa Storage Explorer o la CLI si la extensión no muestra las colas.

IntelliJ no se incluye porque el explorador de storage de Azure Toolkit for IntelliJ está deprecado. Desde IntelliJ, usa Storage Explorer o la CLI.
