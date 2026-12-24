# El cliente de API Procesor: código generado, headers y token Bearer

> Versión en inglés: [api-procesor-client.md](api-procesor-client.md)

Por cada mensaje, el caso de uso interpreta la fila como un registro (id de cliente, número de documento, número de tarjeta), llama a API Procesor (`POST`, token Bearer) con él y envía el resultado a Kafka (por ahora un mock) con los campos sensibles cifrados. Un mensaje que no se puede procesar va a `queue02`. Este documento explica cómo se genera el cliente REST, de dónde sale cada header, cómo todos los hilos worker comparten el token Bearer y cómo probar el flujo en local.

## 1. Generación del cliente

El cliente no se escribe a mano. Se genera durante el build a partir del contrato OpenAPI `src/main/resources/openapi/api-procesor-v1.yaml`:

| Pieza               | Valor                                                                                                                                              |
| ------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------- |
| Dependencia         | `io.quarkiverse.openapi.generator:quarkus-openapi-generator` `2.17.0-lts`                                                                          |
| Por qué esa versión | Es la línea LTS que acompaña al stream LTS de Quarkus 3.33. Las versiones 2.2x no LTS no tienen soporte a largo plazo, y la 3.x apunta a Quarkus 4 |
| Disparador          | El goal `generate-code` de `quarkus-maven-plugin`, que se ejecuta con `mvn compile`                                                                |
| Salida              | `target/generated-sources/open-api/pe/aravello/infrastructure/rest/apiprocesor/generated/`                                                         |
| Tipos generados     | `api/ProcessesApi`, `model/ProcessRequest`, `model/ProcessResponse`, `model/ErrorResponse`             |

El contrato define `POST /api/v1/processes/{processId}?attempt=N`, un body `ProcessRequest` (`customerId`, `documentNumber` y `cardNumber` obligatorios, `enqueuedAt`), una respuesta `ProcessResponse` (`processId`, `status` `PROCESSED` o `REJECTED`, `message`), los errores 400, 401, 429 y 500, y cinco parámetros de header obligatorios (sin esquema de seguridad): `Authorization`, `X-Correlation-Id`, `X-Channel-Id`, `X-Request-Id` (uuid) y `X-Source-System`.

La configuración de codegen en `application.yml`:

```yaml
quarkus:
  openapi-generator:
    codegen:
      input-base-dir: src/main/resources/openapi
      spec:
        api_procesor_v1_yaml:
          base-package: pe.aravello.infrastructure.rest.apiprocesor.generated
          config-key: api-procesor
          return-response: true
```

`return-response: true` hace que cada método devuelva `jakarta.ws.rs.core.Response` en lugar del modelo, para que el adapter pueda leer el status HTTP. El adapter lee el body con `readEntity(ProcessResponse.class)` y cierra la respuesta con try-with-resources. Los status de error (4xx/5xx) nunca devuelven un `Response`: el mapper de excepciones por defecto de MicroProfile sigue lanzando `WebApplicationException`, sin importar el tipo de retorno, así que el manejo del 401 que se describe más abajo no cambia.

Para cambiar el cliente, edita el YAML y ejecuta `mvn compile` (funciona en cmd y Git Bash). Nunca edites el código generado. La clave del spec es el nombre de archivo saneado: `api-procesor-v1.yaml` se convierte en `api_procesor_v1_yaml`. Solo el adaptador `ApiProcesorRestAdapter` toca los tipos generados; la capa de aplicación ve únicamente `ProcessorGateway` y los records de dominio.

## 2. De dónde sale cada header

| Header             | Origen                                            | Valor                                                                     |
| ------------------ | ------------------------------------------------- | ------------------------------------------------------------------------- |
| `Authorization`    | Lógica en `ApiProcesorRestAdapter`                | `Bearer <token>` desde la caché compartida del token (sección 3)          |
| `X-Correlation-Id` | El mensaje de entrada                             | Estable entre reintentos del mismo mensaje                                |
| `X-Channel-Id`     | Propiedad `app.rest.api-procesor.headers.channel-id` | El mismo valor en cada llamada                                         |
| `X-Request-Id`     | Lógica en `ApiProcesorRestAdapter`                | Un UUID nuevo por llamada, así que cambia en cada reintento               |
| `X-Source-System`  | Propiedad `app.rest.api-procesor.headers.source-system` | El mismo valor en cada llamada (por defecto, el nombre de la aplicación) |

### Siempre el mismo header, desde una propiedad

El contrato declara cada header como parámetro del método generado, así que el adaptador los completa todos en un solo lugar. Los valores fijos vienen de `app.rest.api-procesor.headers`, leído con `ApiProcesorProperties` (`@ConfigMapping`):

```yaml
app:
  rest:
    api-procesor:
      headers:
        channel-id: ${API_PROCESOR_CHANNEL_ID}            # X-Channel-Id
        source-system: ${quarkus.application.name}        # X-Source-System
```

- `channel-id` alimenta `X-Channel-Id` y `source-system` alimenta `X-Source-System`. Para agregar otro header fijo, decláralo en el contrato, agrégalo a `ApiProcesorProperties.Headers` y pásalo en la llamada del adaptador.
- `Authorization` se arma en cada llamada como `Bearer ` más el token leído de `AccessTokenCache`; ese mismo valor de token es el que recibe `invalidate(token)` ante un `401`.

### La lógica de `X-Request-Id`

El adaptador crea `UUID.randomUUID()` en cada llamada. Cuando un mensaje se reintenta tras el visibility timeout, `X-Correlation-Id` se mantiene (identifica el mensaje) y `X-Request-Id` cambia (identifica el intento). Así los logs de API Procesor distinguen los intentos de un mismo mensaje.

## 3. El token Bearer

Muchos hilos worker llaman a API Procesor al mismo tiempo, y el token dura 5 minutos. Ningún hilo debe pedir su propio token al servidor de autenticación, y ninguno debe esperar uno mientras procesa un mensaje.

```
StartupEvent (@Priority(APPLICATION), antes de que arranque el consumidor)
        │ obtiene el primer token
        ▼
 AccessTokenCache  ◄──────────── AccessTokenRefreshJob (@Scheduled, cada 15 s)
 (un token por pod)              llama a refreshIfDue()
        ▲
        │ token(): lectura volatile
 queue01-worker-0 ... queue01-worker-15
```

- **`AuthServerRestClient`** llama a `POST /oauth2/token` sin body y con los query params `grant_type=client_credentials`, `client_id`, `client_secret` y `scope` (de `app.rest.auth-server.scope`). La respuesta trae `access_token`, `token_type` y `expires_in`. Como el contrato del servidor de autenticación pone el secret en la URL, nunca actives el logging de requests del REST client para `auth-server`: el secret terminaría en los logs.
- **`AccessTokenCache`** guarda un token por pod. En la ruta caliente, `token()` es una lectura volatile: sin lock y sin red.
- **`AccessTokenRefreshJob`** obtiene el primer token en el `StartupEvent` con `@Priority(APPLICATION)`, así que corre antes de que arranque el consumidor de la cola (un fallo al arrancar no es fatal). Después, `@Scheduled(every = "15s", concurrentExecution = SKIP)` llama a `refreshIfDue()`.
- **La renovación toca en `expiresAt - refresh-before-expiry`.** Con un token de 5 minutos y `60s`, es el minuto 4. El margen se limita a la mitad de la vida del token.
- **Respaldo single-flight.** Si no hay un token utilizable (expirado), el hilo que llama obtiene uno de forma síncrona. Un `ReentrantLock` hace que todos los llamadores concurrentes compartan esa única llamada de autenticación.
- **Si una renovación falla se conserva el token actual** hasta que expire.
- **Falla rápido tras una obtención fallida.** Durante `app.rest.auth-server.failure-backoff` (`5s`) después de que el servidor de autenticación falla, los llamadores sin token reciben un error de inmediato en lugar de hacer fila detrás del lock esperando un timeout de lectura cada uno. Con 16 workers y un timeout de 5 s, el último esperaría 80 s, más que el visibility timeout de 60 s.
- **Un `401` descarta el token y reintenta una vez.** Si API Procesor rechaza el token antes de que expire (revocado, rotación de llaves), `ApiProcesorRestAdapter` llama a `invalidate(token)` y repite la llamada con un token nuevo en el mismo intento de entrega. `invalidate` descarta solo el token rechazado, así que cuando muchos hilos reciben un `401` a la vez, solo el primero provoca una nueva obtención. Un segundo `401` hace fallar el intento.
- **Sin proveedor de credenciales.** El contrato no tiene el esquema `bearerAuth`, así que el cliente generado no agrega autenticación propia: `ApiProcesorRestAdapter` lee el token de la caché y pasa `Bearer <token>` como argumento `Authorization` de `createProcess`. Como ahora el token es un header más, el logging de requests del REST client para `api-procesor` lo imprimiría: tampoco lo actives.
- `AccessToken.toString()` nunca imprime el token.

### Por qué un tick de 15 segundos y no `every = "4m"`

En el camino feliz ambos renuevan en el minuto 4. Se diferencian tras una renovación fallida:

| Minuto | `every = "4m"`                                             | Tick cada 15 s                    |
| ------ | ---------------------------------------------------------- | --------------------------------- |
| 0:00   | Token emitido (expira en 5:00)                             | Token emitido (expira en 5:00)    |
| 4:00   | La renovación falla (servidor de autenticación caído)      | La renovación falla               |
| 4:15   | Nada                                                       | Reintenta y funciona: token nuevo |
| 5:00   | El token expira, la siguiente renovación es recién en 8:00 | Sin problema                      |

Con un intervalo fijo de 4 minutos, un fallo deja al pod sin token hasta por 3 minutos. El tick corto reintenta en segundos y, cuando el token está vigente, cuesta una sola comparación. El token nunca agrega latencia al procesamiento de un mensaje.

## 4. Stubs de WireMock

Los stubs están en `src/test/resources/wiremock/mappings/`. El perfil de carga tiene copias en `wiremock-load/mappings/`, donde el stub de la API espera entre 200 y 800 ms.

| Archivo                            | Comportamiento                                                                                                                                                   |
| ---------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `auth-token.json`                  | Acepta los query params client id `local-client`, secret `local-secret` y scope `api-procesor.process`; devuelve un token `local-<random>` con `expires_in` 300                                           |
| `auth-token-invalid-client.json`   | Respaldo con prioridad 10: `401 invalid_client`                                                                                                                  |
| `api-procesor-create-process.json` | Exige el token Bearer, el query param `attempt`, los headers `Authorization`, `X-Correlation-Id`, `X-Channel-Id`, `X-Request-Id` y `X-Source-System: poc-azure-queue` y los campos del body `$.customerId`, `$.documentNumber` y `$.cardNumber`; devuelve `processId` igual al id de la ruta |
| `api-procesor-unauthorized.json`   | Respaldo con prioridad 10: `401`                                                                                                                                 |

`application-local.yml` apunta tanto API Procesor como el servidor de autenticación a `http://localhost:8089`, con channel id `WORKER`.

## 5. Salud

El check de readiness `api-procesor-token` (`AccessTokenReadinessCheck`) está en `DOWN` mientras no haya un token utilizable, y reporta `expiresAt` como dato. Es solo de readiness: una caída del servidor de autenticación nunca debe reiniciar los pods, así que jamás alimenta el liveness.

## 6. Límites conocidos

| Límite                                                     | Efecto                                                                                                                                                 |
| ---------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------ |
| **`429` y `Retry-After` no se manejan**                    | Ya está pendiente, consulta [capacity-planning.es.md](capacity-planning.es.md)                                                                         |
| **Cada pod obtiene su propio token**                       | N réplicas significan N solicitudes de token cada 4 minutos                                                                                            |
| **Kafka es un mock**                                       | Solo registra logs. El adaptador real debe esperar la confirmación del broker antes de retornar, porque el mensaje de entrada se elimina justo después |

## 7. Pruébalo en local

Inicia Azurite y la aplicación como en [local-azurite.es.md](local-azurite.es.md) y, con `AZURE_STORAGE_CONNECTION_STRING` definida (funciona en cmd y Git Bash):

```shell
az storage message put -q queue01 --content "CUST-001|12345678|4111111111111111" --only-show-errors
az storage message peek -q queue02 --only-show-errors --query "[].content" -o tsv
```

El log de la aplicación muestra la línea del mock de Kafka, con los números de documento y de tarjeta cifrados (`v1:` más Base64):

```
[mock] Kafka record sent to topic processed-records, key <correlationId>: {"processId":"<messageId>","status":"PROCESSED","message":"hello world","customerId":"CUST-001","encryptedDocumentNumber":"v1:...","encryptedCardNumber":"v1:...",...}
```

El comando `peek` no imprime nada: si todo sale bien, `queue02` no recibe nada. Pon una fila inválida como `CUST-001|12345678` (dos campos) y `peek` la imprime sin cambios, porque se desvió a `queue02`. Envía 20 filas válidas a la vez y el registro de solicitudes de WireMock muestra una sola solicitud de token.
