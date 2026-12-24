# El perfil mock-queue: ejecutar el flujo sin Azure Storage Queue

> Versión en inglés: [mock-queue.md](mock-queue.md)

El perfil `mock-queue` reemplaza las dos colas por un endpoint HTTP. Envías el contenido del mensaje con un `POST`, el worker ejecuta el flujo normal (API Procesor, mock de Kafka) y la respuesta es el resultado: el evento de Kafka, o el motivo por el que el mensaje se desvió a `queue02`. Nada se conecta a Azure, así que no necesitas Azurite ni una cuenta de almacenamiento.

## 1. Qué cambia

| Pieza                                                       | Por defecto         | Con `mock-queue`                                                   |
| ----------------------------------------------------------- | ------------------- | ------------------------------------------------------------------ |
| `AzureQueueConsumer` (consulta `queue01`)                   | Activo              | No se construye                                                    |
| Health checks `queue01-poller` y `queue01-consumer`         | Activos             | No se construyen (solo queda `api-procesor-token`)                 |
| Publicador de `queue02` (mensajes fallidos)                 | `AzureQueueFailedMessagePublisher` | `MockQueueFailedMessagePublisher`: registra en el log solo la longitud del texto original, no guarda nada |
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

El body de la petición es el contenido del mensaje, exactamente lo que pondrías en `queue01`: una fila de campos separados por `|`. Los tres primeros son `customerId`, `documentNumber` y `cardNumber`; los campos extra al final se ignoran. Datos opcionales:

| Dato               | Dónde        | Por defecto                 | Significado                                            |
| ------------------ | ------------ | --------------------------- | ------------------------------------------------------ |
| `X-Message-Id`     | Header       | Un UUID nuevo               | Id del mensaje; API Procesor lo recibe como `processId` |
| `X-Correlation-Id` | Header       | El id del mensaje           | Id de correlación, como hace el consumer de Azure      |
| `attempt`          | Query param  | `1`                         | Intento de entrega, se envía a API Procesor            |

Git Bash:

```shell
curl -i -X POST "http://localhost:8090/mock-queue/queue01/messages?attempt=1" -H 'Content-Type: text/plain' -H 'X-Correlation-Id: my-correlation' -d 'CUST-001|12345678|4111111111111111'
```

cmd:

```shell
curl -i -X POST "http://localhost:8090/mock-queue/queue01/messages?attempt=1" -H "Content-Type: text/plain" -H "X-Correlation-Id: my-correlation" -d "CUST-001|12345678|4111111111111111"
```

Respuesta:

```
HTTP/1.1 200 OK
X-Correlation-Id: my-correlation
X-Message-Id: b8f7470f-b774-49e0-933b-318c389ec37e

{"status":"PROCESSED","event":{"processId":"b8f7470f-b774-49e0-933b-318c389ec37e","status":"PROCESSED","message":"hello world","customerId":"CUST-001","encryptedDocumentNumber":"v1:...","encryptedCardNumber":"v1:...","enqueuedAt":"..."},"reason":null}
```

Los campos cifrados cambian en cada llamada (IV aleatorio). Una fila que no se puede procesar también devuelve `200`, con `DIVERTED` y el motivo: el texto original habría ido a `queue02`.

```shell
# Git Bash: una fila con solo dos campos
curl -s -X POST "http://localhost:8090/mock-queue/queue01/messages" -H 'Content-Type: text/plain' -d 'CUST-001|12345678'
```

```shell
:: cmd
curl -s -X POST "http://localhost:8090/mock-queue/queue01/messages" -H "Content-Type: text/plain" -d "CUST-001|12345678"
```

```
{"status":"DIVERTED","event":null,"reason":"invalid message: expected at least 3 fields separated by '|', found 2"}
```

Un `attempt` mayor que `app.worker.max-delivery-attempts` (5 por defecto) también desvía el mensaje sin procesarlo, por ejemplo `?attempt=6`.

| Status | Cuándo                                                 | Body                                   |
| ------ | ------------------------------------------------------ | -------------------------------------- |
| `200`  | El flujo terminó, o el mensaje se desvió               | `{"status":"PROCESSED\|DIVERTED","event":...,"reason":...}` |
| `400`  | Body vacío o `attempt` menor que 1                     | `{"messageId":null,"error":"..."}`     |
| `500`  | Una falla que la cola real reentregaría (API Procesor, servidor de autenticación, Kafka...) antes del último intento | `{"messageId":"...","error":"..."}` |

Las líneas del log llevan `messageId` y `correlationId` en el MDC, igual que con un mensaje de la cola:

```
[messageId=b8f7470f-...] [mock] Message received on queue01 (attempt 1)
[messageId=b8f7470f-...] [mock] Kafka record sent to topic processed-records, key my-correlation: {...}
[messageId=b8f7470f-...] Message processed with status PROCESSED and sent to Kafka
```

## 4. Diferencias con la cola real

- **Sin reentrega.** Una falla que la cola reentregaría se devuelve como `500`. Envía el mensaje de nuevo, con un `attempt` mayor si quieres imitar un reintento; en el último intento (`attempt` igual a `app.worker.max-delivery-attempts`) el mensaje se desvía en lugar de fallar.
- **Sin límite de concurrencia.** Cada petición corre en un hilo worker de Quarkus, fuera del semáforo de `app.worker.concurrency`. Usa el consumer real para pruebas de carga ([load-testing.es.md](load-testing.es.md)).
- **Síncrono.** La respuesta espera todo el flujo, así que su tiempo es el tiempo del flujo.
- **No se guarda nada en `queue02`.** El texto original desviado no se conserva en ningún lugar: el log muestra solo su longitud, porque el texto puede contener datos sensibles. Usa Azurite ([local-azurite.es.md](local-azurite.es.md)) para ver qué llega a `queue02`.
