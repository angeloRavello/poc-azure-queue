# El perfil mock-queue: ejecutar el flujo sin Azure Storage Queue

> Versión en inglés: [mock-queue.md](mock-queue.md)

El perfil `mock-queue` reemplaza las dos colas por un endpoint HTTP. Envías el contenido del mensaje con un `POST`, el worker ejecuta el flujo normal (API Procesor, mock de Kafka) y la respuesta es lo que se habría publicado en `queue02`. Nada se conecta a Azure, así que no necesitas Azurite ni una cuenta de almacenamiento.

## 1. Qué cambia

| Pieza                                                       | Por defecto         | Con `mock-queue`                                                   |
| ----------------------------------------------------------- | ------------------- | ------------------------------------------------------------------ |
| `AzureQueueConsumer` (consulta `queue01`)                   | Activo              | No se construye                                                    |
| Health checks `queue01-poller` y `queue01-consumer`         | Activos             | No se construyen (solo queda `api-procesor-token`)                 |
| Publicador de `queue02`                                     | `AzureQueueMessagePublisher` | `MockQueueMessagePublisher`: registra el payload en el log y se lo devuelve a quien llama |
| Servidor HTTP principal                                     | Apagado             | Encendido, puerto `8090`, con `POST /mock-queue/queue01/messages`  |
| `ProcessMessageUseCase`, cliente de API Procesor, mock de Kafka | Igual           | Igual                                                              |

La selección usa `@IfBuildProfile` y `@UnlessBuildProfile`, así que ocurre en tiempo de **build**. Funciona en `mvn quarkus:dev` y en un jar construido con el perfil. Un jar construido con el perfil por defecto `prod` no contiene el endpoint, y arrancarlo con `-Dquarkus.profile=mock-queue` no lo agrega.

El puerto es `8090`, no `8080`, porque en Windows Docker Desktop y WSL suelen ocupar el `8080`.

## 2. Arrancarlo

`mock-queue` solo reemplaza las colas. Se combina con `local`, que trae los stubs de WireMock para API Procesor y el servidor de autenticación. El [perfil local de Maven](../README.es.md#perfil-local-de-maven) ya define `quarkus.profile=local,mock-queue`, así que basta con activarlo.

Git Bash:

```shell
ENABLE_MAVEN_LOCAL_PROFILE=true mvn quarkus:dev
```

cmd (sin espacio antes de `&&`):

```shell
set ENABLE_MAVEN_LOCAL_PROFILE=true&& mvn quarkus:dev
```

PowerShell:

```shell
$env:ENABLE_MAVEN_LOCAL_PROFILE='true'; mvn quarkus:dev
```

Sin el perfil de Maven, selecciona los dos perfiles de Quarkus manualmente. PowerShell necesita el argumento `-D` entre comillas, o Maven falla:

```shell
mvn quarkus:dev -Dquarkus.profile=local,mock-queue
```

```shell
mvn quarkus:dev '-Dquarkus.profile=local,mock-queue'
```

El log muestra `Profiles mock-queue,local activated` y `Listening on: http://localhost:8090`. Para ejecutar contra Azurite, sobrescribe el perfil con `-Dquarkus.profile=local` ([local-azurite.es.md](local-azurite.es.md)).

## 3. Enviar un mensaje

El body de la petición es el contenido del mensaje, exactamente lo que pondrías en `queue01`. Datos opcionales:

| Dato               | Dónde        | Por defecto                 | Significado                                            |
| ------------------ | ------------ | --------------------------- | ------------------------------------------------------ |
| `X-Message-Id`     | Header       | Un UUID nuevo               | Id del mensaje; API Procesor lo recibe como `processId` |
| `X-Correlation-Id` | Header       | El id del mensaje           | Id de correlación, como hace el consumer de Azure      |
| `attempt`          | Query param  | `1`                         | Intento de entrega, se envía a API Procesor            |

Git Bash:

```shell
curl -i -X POST "http://localhost:8090/mock-queue/queue01/messages?attempt=1" -H 'Content-Type: application/json' -H 'X-Correlation-Id: my-correlation' -d '{"name":"world"}'
```

cmd:

```shell
curl -i -X POST "http://localhost:8090/mock-queue/queue01/messages?attempt=1" -H "Content-Type: application/json" -H "X-Correlation-Id: my-correlation" -d "{\"name\":\"world\"}"
```

Respuesta:

```
HTTP/1.1 200 OK
X-Correlation-Id: my-correlation
X-Message-Id: b8f7470f-b774-49e0-933b-318c389ec37e

{"processId":"b8f7470f-b774-49e0-933b-318c389ec37e","status":"PROCESSED","message":"hello world"}
```

| Status | Cuándo                                                 | Body                                   |
| ------ | ------------------------------------------------------ | -------------------------------------- |
| `200`  | El flujo terminó                                       | El payload que iría a `queue02`        |
| `400`  | Body vacío o `attempt` menor que 1                     | `{"messageId":null,"error":"..."}`     |
| `500`  | El flujo falló (API Procesor, servidor de autenticación, Kafka...) | `{"messageId":"...","error":"..."}` |

Las líneas del log llevan `messageId` y `correlationId` en el MDC, igual que con un mensaje de la cola:

```
[messageId=b8f7470f-...] [mock] Message received on queue01 (attempt 1)
[messageId=b8f7470f-...] [mock] Kafka record sent to topic processed-records, key my-correlation: {...}
[messageId=b8f7470f-...] [mock] Message published to queue02: {...}
```

## 4. Diferencias con la cola real

- **Sin reentrega.** Un fallo se devuelve como `500`. Envía el mensaje de nuevo, con un `attempt` mayor si quieres imitar un reintento.
- **Sin límite de concurrencia.** Cada petición corre en un hilo worker de Quarkus, fuera del semáforo de `worker.concurrency`. Usa el consumer real para pruebas de carga ([load-testing.es.md](load-testing.es.md)).
- **Síncrono.** La respuesta espera todo el flujo, así que su tiempo es el tiempo del flujo.
- **Ids de mensaje únicos.** La respuesta se asocia al payload publicado por el id del mensaje. Dos peticiones concurrentes con el mismo `X-Message-Id` pueden recibir el resultado de la otra.
