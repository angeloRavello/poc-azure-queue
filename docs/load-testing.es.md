# Pruebas de carga locales

[English version](load-testing.md)

Esta guía llena `queue01` con miles de mensajes de una sola vez y observa cómo el worker los procesa mientras el stub de API Procesor responde con una demora aleatoria de 200 a 800 ms. Parte de la configuración local de [local-azurite.es.md](local-azurite.es.md).

**Qué puede decirte una prueba local y qué no.** Muestra cómo se comporta el worker con una cola acumulada: throughput estable, reintentos, sondas de salud, un apagado ordenado con trabajo en curso. No puede medir el techo real del worker, porque Azurite y el stub de WireMock se saturan antes (consulta la [sección 6](#6-resultados-medidos-en-esta-prueba-de-concepto)). Para obtener números de dimensionamiento, ejecuta el mismo procedimiento contra una cuenta real de Azure Storage, como describe [capacity-planning.es.md](capacity-planning.es.md#32-procedimiento-de-la-prueba-de-carga).

## 1. Qué necesitas

Todo lo de [local-azurite.es.md](local-azurite.es.md): Node.js y Azurite en la carpeta `.azurite`, la Azure CLI, Maven y un JDK. La carga se envía con `curl`, que viene incluido en Windows 10 y posteriores y en Git Bash. Nada requiere permisos de administrador.

## 2. El perfil `load`

El perfil de Quarkus `load` se combina con `local`: `-Dquarkus.profile=local,load`. Cambia dos cosas:

| Configuración | Valor | Por qué |
|---|---|---|
| `quarkus.wiremock.devservices.files-mapping` | `src/test/resources/wiremock-load` | El mismo stub de API Procesor, pero cada respuesta espera un tiempo aleatorio entre 200 y 800 ms (`delayDistribution` de tipo `uniform`) |
| `quarkus.log.category."pe.aravello".level` | `INFO` | `DEBUG` registra cada mensaje dos veces; al ritmo de una prueba de carga eso es ruido |

El mapping del stub es `src/test/resources/wiremock-load/mappings/api-procesor-create-process.json`. Cambia ahí `lower` y `upper` para simular una API más rápida o más lenta.

## 3. Ejecutar la prueba

Los comandos se muestran para cmd y Git Bash. Ambos se validaron en Windows.

### 3.1 Inicia Azurite en memoria

```bat
.azurite\node_modules\.bin\azurite-queue --inMemoryPersistence --queuePort 10001 --skipApiVersionCheck
```

```bash
.azurite/node_modules/.bin/azurite-queue --inMemoryPersistence --queuePort 10001 --skipApiVersionCheck
```

Usa `--inMemoryPersistence` para las pruebas de carga. Con persistencia en disco, Azurite se cayó (segmentation fault) durante una corrida de unos pocos miles de mensajes. Para reiniciar, detén Azurite y vuelve a iniciarlo: en memoria, todo desaparece. No uses `az storage message clear` sobre una cola grande: con 16,000 mensajes bloqueó Azurite por más de 5 minutos.

### 3.2 Crea las colas y un token SAS

La carga va directo a la API REST de la cola con un token SAS, porque una llamada a `az` por mensaje tarda cerca de un segundo.

cmd:

```bat
set AZURE_STORAGE_CONNECTION_STRING=DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;
az storage queue create -n queue01 --only-show-errors
az storage queue create -n queue02 --only-show-errors
for /f "delims=" %a in ('az storage queue generate-sas -n queue01 --permissions rap --expiry 2030-01-01 -o tsv --only-show-errors') do set SAS=%a
set Q=http://127.0.0.1:10001/devstoreaccount1/queue01
```

Git Bash:

```bash
export AZURE_STORAGE_CONNECTION_STRING="DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;"
az storage queue create -n queue01 --only-show-errors
az storage queue create -n queue02 --only-show-errors
SAS=$(az storage queue generate-sas -n queue01 --permissions rap --expiry 2030-01-01 -o tsv --only-show-errors | tr -d '\r')
Q=http://127.0.0.1:10001/devstoreaccount1/queue01
```

El SAS otorga `r` (leer el largo de la cola), `a` (agregar mensajes) y `p` (procesar). `tr -d '\r'` quita el fin de línea de Windows que `az` agrega en Git Bash.

### 3.3 Carga la cola

Carga los mensajes **antes** de iniciar la aplicación, para que la prueba empiece con la cola llena. Todos los mensajes son la misma fila válida, `CUST-001|12345678|4111111111111111` (campos separados por `|`): un mensaje que no sea una fila de al menos tres campos se desvía a `queue02` en lugar de pasar por el stub de API Procesor, y la prueba mediría el camino equivocado. Un solo proceso de `curl` los envía en paralelo: `[1-5000]` repite la solicitud 5,000 veces mediante globbing de URL, y `-Z` ejecuta hasta 50 a la vez. El query parameter `n` solo alimenta el globbing; Azure lo ignora.

cmd:

```bat
curl -s -Z --parallel-max 50 -X POST -d "<QueueMessage><MessageText>CUST-001|12345678|4111111111111111</MessageText></QueueMessage>" "%Q%/messages?%SAS%&n=[1-5000]" > NUL
curl -sI "%Q%?comp=metadata&%SAS%" | findstr /i approximate
```

Git Bash:

```bash
curl -s -Z --parallel-max 50 -X POST -d '<QueueMessage><MessageText>CUST-001|12345678|4111111111111111</MessageText></QueueMessage>' "$Q/messages?$SAS&n=[1-5000]" > /dev/null
curl -sI "$Q?comp=metadata&$SAS" | grep -i approximate
```

El segundo comando imprime `x-ms-approximate-messages-count: 5000`. Contra Azurite en memoria esto carga unos 2,600 mensajes por segundo (20,000 en 7.6 s).

**Mantén la cola en 5,000 mensajes o menos.** Azurite se vuelve más lento a medida que la cola crece: con unos 19,000 mensajes, cada operación tardó de 300 a 450 ms en lugar de 10 a 20 ms, y la prueba midió a Azurite en lugar del worker.

### 3.4 Inicia la aplicación

cmd:

```bat
set WORKER_CONCURRENCY=16
mvn quarkus:dev -Dquarkus.profile=local,load
```

Git Bash:

```bash
WORKER_CONCURRENCY=16 mvn quarkus:dev -Dquarkus.profile=local,load
```

`-Dquarkus.profile=local,load` también funciona cuando el perfil de Maven `local` está activo: el valor de la línea de comandos tiene prioridad sobre el que define el perfil.

### 3.5 Observa cómo se vacía

Imprime el largo de la cola cada 10 segundos, desde la terminal donde están definidas `Q` y `SAS`.

cmd:

```bat
for /l %i in (1,1,30) do @(curl -sI "%Q%?comp=metadata&%SAS%" | findstr /i approximate & timeout /t 10 > NUL)
```

Git Bash:

```bash
for i in $(seq 30); do date +%T; curl -sI "$Q?comp=metadata&$SAS" | grep -i approximate; sleep 10; done
```

El throughput es la baja de cada intervalo dividida entre su duración. El conteo incluye los mensajes que se están procesando (están ocultos, no eliminados), así que ignora el primer intervalo.

Observa también:

- **Salud:** `curl localhost:9000/q/health` se mantiene en `UP`.
- **Errores:** líneas `ERROR` en el log de la aplicación. `Processing failed ... timeout period of 10000ms has been exceeded` significa que las llamadas REST están esperando al stub (consulta la sección 5).
- **CPU y memoria:** el Administrador de tareas, o JDK Mission Control (un ZIP portable) conectado al proceso de Quarkus.
- **Apagado ordenado:** presiona `q` en la terminal de Quarkus mientras la cola todavía se está vaciando. El log muestra `Stopping consumer, waiting for in-flight messages`, y no se pierde nada: los mensajes sin terminar reaparecen después del visibility timeout.

## 4. Qué esperar

Con la demora promedio del stub de 500 ms, cada mensaje tarda `W ≈ 0.52 s` de punta a punta. La ley de Little da el throughput:

```
throughput = concurrency / W
16 / 0.52 s ≈ 31 msg/s
```

La prueba lo confirmó: 30 msg/s con `WORKER_CONCURRENCY=16`. Si mides mucho menos, el cuello de botella es otra cosa y no el worker; la sección 6 lista los que se encontraron.

## 5. Concurrencia mayor a 16

El Dev Service de WireMock corre con el valor por defecto de WireMock de **25 hilos para atender solicitudes**, y cada respuesta con demora mantiene ocupado su hilo. El stub llega como máximo a unas `25 / 0.5 s = 50` solicitudes por segundo, y la extensión no tiene ninguna configuración para cambiarlo. Con `WORKER_CONCURRENCY=64`, las llamadas REST hicieron cola en el stub hasta llegar al read timeout de 10 s.

Para una concurrencia mayor, ejecuta WireMock standalone con respuestas asíncronas, que no retienen un hilo durante la demora. Descarga el JAR una sola vez en la carpeta `.wiremock`, ignorada por git (el mismo comando en cmd y Git Bash):

```shell
mvn dependency:copy -Dartifact=org.wiremock:wiremock-standalone:3.13.0 -DoutputDirectory=.wiremock
java -jar .wiremock/wiremock-standalone-3.13.0.jar --port 8089 --root-dir src/test/resources/wiremock-load --async-response-enabled true --async-response-threads 200 --container-threads 200 --disable-request-logging
```

Luego inicia la aplicación con el Dev Service desactivado, para que use este stub en el mismo puerto:

```shell
mvn quarkus:dev -Dquarkus.profile=local,load -Dquarkus.wiremock.devservices.enabled=false
```

El stub standalone respondió 500 solicitudes, 100 a la vez, en 3 s.

## 6. Resultados medidos en esta prueba de concepto

Una corrida en una laptop con Windows: Azurite en memoria, la aplicación en `quarkus:dev`, demora del stub de 200 a 800 ms.

| Stub | `concurrency` | Cola | Throughput | Cuello de botella |
|---|---|---|---|---|
| Dev Service | 16 | 3,000 | 30 msg/s | Ninguno: coincide con `16 / 0.52 s` |
| Dev Service | 16 | cerca de 19,000 | 12 msg/s | Azurite: de 300 a 450 ms por operación, su proceso de Node al 100% de un core |
| Dev Service | 64 | 5,000 | cerca de 38 msg/s, con timeouts de REST | El stub: 25 hilos |
| Standalone | 64 | 5,000 | 38 msg/s, sin errores | Azurite: Node al 100% de un core, de 230 a 560 ms por operación |

Cómo leerlo:

- **El worker se comporta según el diseño** hasta el punto en que sus dependencias se saturan: el throughput sigue la ley de Little, las fallas se reintentan y no se pierde nada.
- **En local, el techo está en unos 40 msg/s**, y es de Azurite. Azurite es un solo proceso de Node.js, y cada mensaje le cuesta al menos dos operaciones: la recepción y la eliminación. El techo se midió cuando cada mensaje costaba además una publicación en `queue02`; ahora esa escritura ocurre solo con los mensajes fallidos, así que el techo real puede ser algo mayor.
- **El worker casi no usó CPU.** A 38 msg/s la aplicación usó cerca del 4% de un core, así que el trabajo de CPU por mensaje ronda 1 ms. Eso respalda la suposición de carga limitada por I/O de [capacity-planning.es.md](capacity-planning.es.md), pero vuelve a medirlo en un pod: el modo dev no es producción.

## 7. Un millón de mensajes

Con `W ≈ 0.52 s`, un pod necesita mucho tiempo, sin importar dónde corra:

| `concurrency` | Throughput por pod | 1,000,000 de mensajes con 1 pod | Con 4 pods |
|---|---|---|---|
| 16 | cerca de 31 msg/s | cerca de 9 h | cerca de 2.3 h |
| 64 | cerca de 123 msg/s | cerca de 2.3 h | cerca de 34 min |

Azurite no puede llegar ahí: se vuelve lento pasados unos pocos miles de mensajes y procesa como máximo unos 40 mensajes por segundo. Haz esa prueba contra una cuenta de almacenamiento real (una cola acepta hasta 2,000 mensajes por segundo) con varias réplicas y KEDA, como describe [capacity-planning.es.md](capacity-planning.es.md). El mismo cargador con `curl` funciona ahí con un token SAS de la cola real sobre `https`.

## 8. Limpieza

- Detén la aplicación (`q` en su terminal) y WireMock standalone, si lo usaste (`Ctrl+C`).
- Detén Azurite. En memoria, eso elimina todas las colas y los mensajes.
- Asegúrate de que los puertos 8089, 9000 y 10001 estén libres antes de la siguiente corrida. En Windows, un `quarkus:dev` detenido desde un IDE o una tarea en segundo plano puede dejar su `java.exe` en ejecución.
