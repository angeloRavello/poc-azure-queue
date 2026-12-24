# Cómo funciona `AzureQueueConsumer` y por qué está construido así

> Versión en inglés: [azure-queue-consumer.md](azure-queue-consumer.md)

`AzureQueueConsumer` (`src/main/java/pe/aravello/infrastructure/messaging/azure/AzureQueueConsumer.java`) es el daemon que lee `queue01` y entrega cada mensaje al caso de uso. Este documento explica su diseño, recorre el código, lista los casos que cubre y expone sus compromisos (trade-offs) con honestidad.

Ningún consumidor de colas es "el mejor" en abstracto. Este es el que mejor se ajusta a las restricciones de este proyecto:

| Restricción | Consecuencia para el diseño |
|---|---|
| Azure Storage Queue, SDK oficial, sin Camel | Azure Storage Queue no tiene modo push, así que el consumidor debe hacer **polling**. |
| Varias réplicas consumen la misma cola | Se apoya en el **visibility timeout** de Azure para los consumidores competidores, y acepta la entrega **at-least-once** (al menos una vez). |
| 2 CPU y 1.5 GiB por pod | **Acotar** el trabajo en curso y nunca retener mensajes que todavía no se pueden procesar. |
| El trabajo está limitado por I/O (una llamada REST y un envío a Kafka) | Bloquear en I/O dentro de un **pool acotado de hilos de plataforma**, un mensaje por hilo. |
| El runtime es **Java 21** | **Sin hilos virtuales**: en Java 21 fijan su hilo portador dentro de `synchronized` (ver la sección 7). |
| Los logs deben correlacionarse por mensaje | Procesar cada mensaje **de principio a fin en un solo hilo**, para que el MDC del logging siga siendo válido. |
| Kubernetes detiene los pods en cualquier momento | **Apagado ordenado** que termina el trabajo en curso dentro de un plazo. |

## 1. Semántica de Azure Storage Queue en la que se apoya el diseño

- **Recibir oculta, no elimina.** `receiveMessages(n, visibilityTimeout)` devuelve hasta `n` mensajes (máximo 32) y los oculta de todos los demás consumidores durante `visibilityTimeout`. Cada mensaje recibido lleva un `popReceipt`.
- **Eliminar necesita el popReceipt.** Un mensaje desaparece solo después de `deleteMessage(id, popReceipt)`. Si nadie lo elimina, vuelve a ser visible cuando expira el timeout, y cualquier réplica puede recibirlo.
- **`dequeueCount` lo mantiene el servicio.** Aumenta en cada recepción, entre todas las réplicas. Eso lo convierte en un contador de intentos confiable sin estado adicional.
- **Sin headers ni cola de mensajes fallidos (dead-letter).** Un mensaje es solo su cuerpo (hasta 64 KB) más campos del servicio. A diferencia de Service Bus, no hay manejo integrado de mensajes poison, así que lo implementa el caso de uso (sección 3.5).

En conjunto, esto da **consumidores competidores sin costo**: las réplicas nunca se coordinan entre sí, y el visibility timeout asegura que un mensaje lo procese una réplica a la vez, siempre que el procesamiento termine antes del timeout.

## 2. Modelo de hilos

```
                       ┌───────────── Semaphore(concurrency) ─────────────┐
                       │  permits = free processing slots in this pod      │
                       └───────────────────────────────────────────────────┘
                             ▲ acquire                      │ release
                             │                              ▼
StartupEvent ──► queue01-poller (1 platform thread)    queue01-worker-N (fixed pool of `concurrency` threads)
                  loop:                                  handle(message):
                   1. reserve k permits                    open MDC(messageId)
                   2. receive(k) from Azure                  use case → delete
                   3. return unused permits                  failure → log, keep in queue
                   4. submit each message ──────────────►    (the use case diverts poison to queue02)
                   5. empty? sleep(backoff)                close MDC, release permit
```

- **Un solo poller** habla con Azure para obtener mensajes. Un único consumidor de la cola mantiene bajo el número de llamadas de recepción y hace simple la contabilidad de permisos.
- **Un hilo worker por mensaje** ejecuta todo el flujo: caso de uso, llamada REST, envío a Kafka, eliminación. Los workers salen de un pool fijo de `app.worker.concurrency` hilos de plataforma. El semáforo nunca deja entrar más mensajes que hilos tiene el pool, así que la cola del pool queda vacía y ningún mensaje espera oculto en memoria.
- **Un semáforo es el único control de concurrencia.** Sus permisos son los espacios de procesamiento del pod (`app.worker.concurrency`, por defecto 16).

## 3. Recorrido por el código

### 3.1 Arranque: `onStart`

```java
void onStart(@Observes StartupEvent event) {
    permits = new Semaphore(config.concurrency());
    workers = Executors.newFixedThreadPool(config.concurrency(), Thread.ofPlatform().name("queue01-worker-", 0).factory());
    running.set(true);
    poller = Thread.ofPlatform().name("queue01-poller").start(this::pollLoop);
}
```

- Observar `StartupEvent` inicia el daemon en cuanto Quarkus está listo, sin disparador HTTP ni scheduler.
- Los recursos se crean aquí, no en el constructor. El inicio y la detención viven en eventos de ciclo de vida equivalentes (`StartupEvent`, `ShutdownEvent`), y el constructor solo recibe dependencias. Eso mantiene el bean libre de efectos secundarios al crearse y permite que las pruebas lo construyan sin iniciar hilos.
- Los hilos con nombre (`queue01-poller`, `queue01-worker-N`) aparecen en los logs y en los thread dumps, lo que facilita mucho depurar en producción.

### 3.2 El ciclo de polling: `pollLoop`

```java
while (running.get()) {
    int reserved = 0;
    try {
        reserved = reservePermits();
        List<QueueMessageItem> messages = receive(reserved);
        permits.release(reserved - messages.size());
        reserved = 0;
        if (messages.isEmpty()) {
            Thread.sleep(config.emptyQueueBackoff());
            continue;
        }
        messages.forEach(message -> workers.execute(() -> handle(message)));
    } catch (InterruptedException e) { ... break; }
      catch (RuntimeException e) { permits.release(reserved); ... sleepQuietly() ... }
}
```

La idea clave es **reservar primero, recibir después**. El poller nunca le pide a Azure más mensajes de los que puede empezar a procesar de inmediato.

Por qué importa: un mensaje recibido inicia su visibility timeout de inmediato. Si el pod recibiera 32 mensajes pero solo pudiera procesar 16, los otros 16 esperarían en memoria mientras su timeout se agota. Podrían reaparecer en la cola y procesarse dos veces, por este pod y por otro. Reservar primero lo descarta.

La contabilidad es exacta en todos los caminos:

- **Menos mensajes de los reservados:** `permits.release(reserved - messages.size())` devuelve de inmediato los espacios no usados.
- **Cada mensaje recibido conserva un permiso** hasta que su worker termina (`finally { permits.release(); }` en `handle`).
- **La recepción falla:** la rama de `RuntimeException` devuelve todos los permisos reservados (`reserved` solo se reinicia a 0 después de una recepción exitosa).
- **Cola vacía o falla:** el poller duerme `emptyQueueBackoff` (2 s por defecto) en lugar de saturar a Azure con consultas continuas.

### 3.3 Reservar permisos: `reservePermits`

```java
permits.acquire();                       // block until at least one slot is free
int wanted = Math.min(Math.min(config.batchSize(), AZURE_MAX_BATCH), config.concurrency());
int extra = 0;
while (extra < wanted - 1 && permits.tryAcquire()) {
    extra++;
}
return extra + 1;
```

- `acquire()` se bloquea mientras el pod está saturado. Eso es la **contrapresión (backpressure)**: cuando todos los espacios están ocupados, el poller deja de llamar a Azure.
- Después toma tantos permisos adicionales como estén libres en ese momento, hasta el tamaño del lote. Nunca espera a completar un lote, porque esperar dejaría espacios libres sin usar.
- `wanted` respeta tres límites a la vez: el tamaño de lote configurado, el máximo de 32 de Azure y la concurrencia del pod.

### 3.4 Procesar un mensaje: `handle` y `process`

```java
private void handle(QueueMessageItem message) {
    try {
        MessageContext context = toContext(message);
        try (var ignored = MessageLogContext.open(context)) {
            process(message, context);
        }
    } catch (RuntimeException e) {
        log.errorf(e, "Cannot read message %s; it will be redelivered", message.getMessageId());
    } finally {
        permits.release();
    }
}

private void process(QueueMessageItem message, MessageContext context) {
    try {
        // Returning normally means processed or diverted to queue02: either way it is done.
        processMessageUseCase.process(context);
        delete(message);
    } catch (RuntimeException e) {
        log.errorf(e, "Processing failed on attempt %d; message will be redelivered", context.attempt());
    }
}
```

Cada capa tiene una sola responsabilidad:

1. **`toContext`** convierte el `QueueMessageItem` de Azure en el record de dominio `MessageContext`. Desde este punto, la capa de aplicación nunca ve un tipo de Azure. `correlationId` es el id del mensaje, porque se mantiene igual entre reintentos y réplicas.
2. **`MessageLogContext.open`** vincula `messageId` y `correlationId` al MDC. Cada línea de log de este mensaje, incluidas las del caso de uso, el adaptador REST y el publicador, lleva el id.
3. **`process`** llama al caso de uso y elimina el mensaje cuando este retorna. La política de reintentos y de mensajes poison no está aquí: vive en el caso de uso (ver 3.5).
4. **`finally { permits.release(); }`** libera el espacio pase lo que pase.

Los dos bloques `try` anidados son deliberados:

- Un `try`-with-resources cierra su recurso **antes** de ejecutar su propio `catch`. Si la falla se capturara al mismo nivel que el MDC, el log de error se escribiría con el MDC ya limpiado, y la línea de log más importante no tendría `messageId`. Capturar dentro de `process` mantiene el log de error dentro del alcance del MDC.
- El `catch` externo cubre un mensaje que no se puede mapear (por ejemplo, uno sin cuerpo). Sin él, el permiso se filtraría y el pod perdería un espacio de procesamiento para siempre.

**Ante una falla, a propósito no se hace nada.** El mensaje no se elimina ni se actualiza. Su visibility timeout expira, Azure lo vuelve a hacer visible con `dequeueCount + 1`, y cualquier réplica lo reintenta. Reintentar no cuesta código ni llamadas adicionales a Azure.

### 3.5 Política de entrega

| Situación | Acción | Resultado |
|---|---|---|
| El caso de uso tiene éxito | `delete` | Procesado una vez (salvo que falle el delete, ver trade-offs) |
| El caso de uso lanza una excepción | Registrar en el log, conservar el mensaje | Se reintenta después de `visibilityTimeout`, posiblemente en otro pod |
| El mensaje no se puede mapear | Registrar en el log, conservar el mensaje | Se reintenta; el espacio se libera |

El caso de uso decide el éxito o la falla retornando con normalidad o lanzando una excepción. El consumidor no necesita conocer la lógica de negocio y ya no elimina los mensajes poison: **la política de reintentos vive en `ProcessMessageService`** (`RetryPolicy`, construida desde `app.worker.max-delivery-attempts`, 5 por defecto), que recibe el número de entrega en `MessageContext.attempt()`:

| Situación en el caso de uso | Acción | Resultado |
|---|---|---|
| La fila no se puede interpretar (`InvalidMessageException`) | Desviar de inmediato | El texto original va a `queue02`, el caso de uso retorna y el consumidor elimina el mensaje. Reintentar no lo arregla |
| Cualquier otra falla, intento por debajo del límite | Lanzar excepción | El consumidor conserva el mensaje y se reentrega después de `visibilityTimeout` |
| Cualquier otra falla en el último intento (`dequeueCount == max`) | Desviar | Igual que arriba: se guarda en `queue02` y luego se elimina de `queue01` |
| `dequeueCount > max` | Desviar sin procesar | Cubre un mensaje cuyos intentos previos tumbaron el pod |
| La propia `queue02` falla al desviar | Lanzar excepción | El mensaje se reentrega; no se pierde nada |

Desviar significa publicar el texto original, sin cambios, en `queue02` (`FailedMessagePublisher`), para que otro flujo pueda reprocesarlo. El caso de uso devuelve un `ProcessingOutcome` (`PROCESSED` o `DIVERTED`, ver [mock-queue.es.md](mock-queue.es.md)); el consumidor lo ignora y elimina en ambos casos.

### 3.6 Apagado: `onStop`

```java
if (!running.compareAndSet(true, false)) return;     // idempotent
long deadline = System.nanoTime() + config.shutdownGracePeriod().toNanos();
poller.interrupt();
poller.join(config.shutdownGracePeriod());          // 1. let the poller finish its current receive
workers.shutdown();                                 // 2. no new tasks
if (!workers.awaitTermination(remaining, NANOSECONDS)) {
    workers.shutdownNow();                          // 3. interrupt stragglers
}
```

El orden importa:

1. **Detener el poller y esperarlo.** Puede estar en medio de un `receive` que ignora la interrupción, como una llamada HTTP bloqueante. Si devuelve mensajes, el poller todavía puede entregárselos a los workers. Cerrar el executor primero rechazaría esas tareas (`RejectedExecutionException`), y los mensajes recibidos quedarían ocultos hasta que venza su timeout.
2. **Dejar de aceptar tareas** y permitir que los mensajes en curso terminen.
3. **Forzar la detención al llegar al plazo.** Los mensajes sin terminar no se pierden: nunca se eliminaron, así que reaparecen después de su visibility timeout.

Los tres pasos comparten un solo plazo (`shutdownGracePeriod`, 20 s por defecto). Kubernetes espera 30 s por defecto antes de enviar `SIGKILL`, así que el valor por defecto deja margen.

`compareAndSet` hace que `onStop` sea seguro de llamar dos veces, o sin un `onStart` previo.

### 3.7 Sondas de salud: `status`

El poller registra cada poll terminado, y `status()` devuelve una instantánea `PollerStatus` para dos checks de MicroProfile Health en `infrastructure/health`:

```java
recordPoll(true);    // after a receive returns, even with no messages
recordPoll(false);   // after a receive throws
```

| Sonda | Endpoint | Falla cuando | Por qué |
|---|---|---|---|
| Liveness (`queue01-poller`) | `/q/health/live` | El hilo del poller murió, o no terminó un poll dentro de `app.worker.poller-stall-timeout` (5 min por defecto) | Solo un reinicio arregla un poller muerto o colgado |
| Readiness (`queue01-consumer`) | `/q/health/ready` | El consumidor no está en ejecución, o su última recepción falló | Controla los despliegues graduales: una versión con una cadena de conexión o un nombre de cola incorrectos nunca queda lista, así que el despliegue se detiene antes de reemplazar los pods anteriores |

La decisión clave: **los errores de recepción nunca hacen fallar el liveness.** Si Azure se cae, todas las réplicas fallan al mismo tiempo, y reiniciarlas no trae Azure de vuelta; solo agrega ciclos de reinicio y arranques en frío. El poller ya espera y reintenta, así que la caída se refleja en el readiness. Esto se verificó deteniendo Azurite: el readiness pasó a `DOWN`, el liveness siguió en `UP`, y ambos volvieron a `UP` cuando Azurite regresó.

El stall timeout debe superar la pausa legítima más larga entre polls: la recepción más lenta (el SDK de Azure reintenta una llamada fallida durante unos 30 s) o que termine un conjunto completo de mensajes en curso (acotado por los timeouts de REST y de publicación). Cinco minutos dejan un margen amplio.

Antes de `onStart` y mientras se drena en el apagado, el liveness reporta `UP`: no hay nada que un reinicio arregle. El readiness reporta `DOWN`.

El worker no expone ninguna API HTTP, así que `quarkus.http.host-enabled=false` mantiene cerrado el servidor HTTP principal y las sondas se sirven solo en el puerto de administración (`quarkus.management.port`, 9000 por defecto).

## 4. Casos cubiertos

Cada caso está verificado en `AzureQueueConsumerTest` (20 pruebas) y `QueueConsumerHealthCheckTest`, con 100% de cobertura de instrucciones, líneas, ramas y métodos.

| Caso | Comportamiento | Prueba |
|---|---|---|
| Mensaje normal | Se construye el contexto de dominio, se llama al caso de uso, se elimina el mensaje | `processesMessageWithItsContextAndDeletesIt` |
| Correlación de logs | `messageId` en el MDC durante el procesamiento | `processesMessageWithItsContextAndDeletesIt` |
| Hilos worker | Los mensajes corren en hilos de plataforma con nombre, nunca en hilos virtuales | `processesMessagesOnPlatformThreads` |
| Correlación de logs ante una falla | `messageId` sigue en el MDC cuando se registra el error | `failureIsLoggedWithMessageIdInMdc` |
| Falla el caso de uso | El mensaje se conserva para reintento; su espacio se libera | `keepsMessageWhenProcessingFailsAndReleasesItsSlot` |
| Cualquier número de entrega | Siempre se delega al caso de uso, que es dueño del límite de reintentos | `delegatesEveryDeliveryToTheUseCaseWhateverItsCount` |
| Mensaje ilegible | Se conserva para reintento; el espacio se libera; se procesa el siguiente mensaje | `unreadableMessageIsLeftInQueueAndReleasesItsSlot` |
| Azure no disponible | Se registra el error, backoff, el polling se reanuda | `keepsPollingAfterReceiveFailure` |
| Tamaño de lote por encima del límite de Azure | Las solicitudes se limitan a 32 | `neverRequestsMoreThanAzureBatchLimit` |
| Pod parcialmente ocupado | Solicita solo tantos mensajes como espacios libres | `requestsOnlyAsManyMessagesAsFreeSlots` |
| Apagado con trabajo en curso | Espera a que termine | `stopWaitsForInFlightMessages` |
| Apagado durante una recepción | Los mensajes devueltos por esa recepción aún se procesan | `stopDispatchesMessagesReturnedByAnInFlightReceive` |
| El trabajo excede el período de gracia | Detención forzada; el mensaje no se elimina, así que se vuelve a entregar | `stopAbandonsMessagesThatOutliveGracePeriod` |
| Apagado durante el backoff | El poller despierta y termina | `stopEndsPollerDuringReceiveBackoff` |
| Se interrumpe el hilo de apagado | Detención forzada; se restaura la bandera de interrupción | `stopForcesShutdownWhenCallingThreadIsInterrupted` |
| Detener dos veces o sin iniciar | No hace nada | `stopWithoutStartIsNoOp` |
| Estado antes de iniciar y después de detener | No está en ejecución | `statusBeforeStartIsNotRunning`, `statusAfterStopIsNotRunning` |
| Estado después de un poll | En ejecución, poller vivo, poll reciente, recepción exitosa | `statusReportsSuccessfulPoll` |
| Estado después de una recepción fallida | Poller vivo, recepción fallida | `statusReportsFailedReceiveAsAPollThatDidNotReachTheQueue` |
| Muere el hilo del poller | Se reporta como no vivo | `statusReportsDeadPoller` |
| Reglas de liveness y readiness | Cada combinación de la tabla de 3.7 | `QueueConsumerHealthCheckTest` |

## 5. Ventajas

- **Correcto con varias réplicas sin ninguna coordinación.** El visibility timeout y `dequeueCount` hacen la coordinación; las réplicas no comparten estado.
- **Ningún mensaje se pierde por una caída.** Eliminar solo después del éxito significa que una caída, un OOM kill o un apagado forzado llevan a una nueva entrega, no a una pérdida.
- **Memoria y CPU acotadas.** Como máximo hay `concurrency` mensajes en curso por pod, y el poller nunca retiene mensajes que no puede procesar. Con un máximo de 64 KB por mensaje, los payloads en memoria son insignificantes dentro de 1.5 GiB.
- **Contrapresión (backpressure) integrada.** Cuando el pod se satura, deja de recibir. Las otras réplicas absorben la carga.
- **Código bloqueante simple.** El caso de uso, el cliente REST y el publicador son Java secuencial simple, sin callbacks, `Mono` ni `Uni`. Un pool de hilos acotado alcanza para la concurrencia que necesita un pod limitado por I/O con 2 CPU.
- **Correlación de logs confiable.** Un mensaje corre en un solo hilo, así que el MDC no necesita propagación.
- **Límite limpio de la arquitectura.** El consumidor es la única clase que conoce los mensajes de Azure. El caso de uso recibe un record de dominio y señala el resultado con una excepción. Migrar a Kafka significa escribir otro adaptador, sin tocar el caso de uso.
- **Fácil de probar.** El consumidor se puede manejar directamente (`onStart`/`onStop`) con mocks, incluidas las condiciones de carrera de concurrencia y apagado.

## 6. Desventajas y límites

Son compromisos deliberados o brechas conocidas. Cada uno indica qué lo cambiaría.

| Límite | Impacto | Cómo abordarlo |
|---|---|---|
| **Latencia del polling** | Un mensaje que llega mientras la cola está vacía espera hasta `emptyQueueBackoff` (2 s). | Reducir el backoff (más llamadas a Azure) o usar backoff exponencial (ver la fila siguiente). |
| **Costo del polling** | Azure cobra por operación. Un pod inactivo hace unas 43,200 llamadas de recepción por día con un backoff de 2 s, multiplicadas por el número de réplicas. | Backoff exponencial en recepciones vacías, por ejemplo de 1 s hasta 30 s, reiniciado con el primer mensaje. |
| **Los mensajes poison se desvían, sin contexto** | Después de `maxDeliveryAttempts` (o de inmediato, si la fila no se puede interpretar) el caso de uso guarda el texto original en `queue02` y el consumidor lo elimina de `queue01`. No se pierde nada, pero `queue02` guarda solo el texto crudo: el motivo está en el log de la aplicación, no en la cola. | Si el otro flujo lo necesita, envolver el texto en un envelope (intentos, último error, timestamp). La idea anterior de `queue01-poison` queda reemplazada por `queue02`. |
| **Visibility timeout fijo** | Si el procesamiento tarda más que `visibilityTimeout`, el mensaje reaparece mientras aún se está procesando, y otra réplica lo procesa en paralelo. | Mantener `visibilityTimeout` por encima de los timeouts REST más el tiempo de publicación (ahora 60 s frente a 12 s de timeouts REST). Para trabajo largo, extender la visibilidad con `updateMessage` mientras se procesa. |
| **At-least-once, no exactly-once** | Son posibles los duplicados: un timeout como el anterior, o un `delete` fallido tras un envío exitoso a Kafka, que envía el registro a Kafka dos veces. | Hacer idempotente el procesamiento downstream, por ejemplo deduplicando por el `messageId` original. Una cola no puede ofrecer exactly-once por sí sola. |
| **Sin orden** | Los mensajes se procesan en paralelo y los reintentos regresan más tarde. | Azure Storage Queue no garantiza orden de todos modos. Si el orden importa, usar sesiones de Service Bus o particiones de Kafka. |
| **Reintentos inmediatos** | Un mensaje fallido se reintenta en cuanto expira su visibility timeout. No hay una demora creciente entre intentos. | Ante una falla, llamar a `updateMessage` con un visibility timeout que crezca con `dequeueCount`. |
| **Un poller por cola** | Una sola llamada de recepción por ciclo limita el throughput de un pod a unos 32 mensajes por viaje de ida y vuelta. | Suficiente para esta carga. Para más throughput, escalar réplicas (por ejemplo con KEDA según el largo de la cola) antes de agregar pollers. |
| **Sin límite de tasa** | El throughput es `concurrency / W`. Si la API downstream se vuelve más rápida, el worker envía más solicitudes por segundo y puede superar el límite de tasa de la API; cada respuesta `429` cuesta entonces una espera de 60 s y, después de `maxDeliveryAttempts`, el mensaje se pierde. | Agregar un token bucket por pod configurado en `target_rate / maxReplicaCount`, y tratar el `429` con `Retry-After`. Consulta [capacity-planning.es.md, sección 7](capacity-planning.es.md#74-la-concurrencia-no-es-un-límite-de-tasa). |
| **Un hilo de plataforma por mensaje en curso** | Cada worker reserva un stack de hilo (cerca de 1 MiB de espacio de direcciones, que se ocupa solo a medida que se usa). Está bien con el valor por defecto de 16 y hasta unos cientos, pero `concurrency` no puede crecer a miles. | Escalar primero con réplicas. En Java 24 o posterior, los hilos virtuales levantarían este límite (ver la sección 7). |

## 7. Alternativas consideradas

| Alternativa | Por qué no se eligió |
|---|---|
| **Apache Camel (`camel-quarkus-azure-storage-queue`)** | Excluida por un requisito del proyecto. Además oculta la semántica de recibir y eliminar que esta prueba de concepto quiere dejar explícita. |
| **SmallRye Reactive Messaging** | Es la forma idiomática de Quarkus para Kafka o AMQP, pero no tiene un conector oficial de Azure Storage Queue. Escribir un conector propio es más trabajo que este consumidor, sin ningún beneficio. |
| **Polling con `@Scheduled` (quarkus-scheduler)** | La frecuencia del polling queda atada a un temporizador en lugar de a la capacidad libre. Las ejecuciones que se solapan requieren cuidado adicional, y el drenado ordenado al apagar es más difícil. No reserva espacios antes de recibir. |
| **SDK asíncrono (`QueueAsyncClient`) con Reactor** | No bloqueante y eficiente, pero mezcla Reactor con el Mutiny de Quarkus. Cada paso puede ejecutarse en un hilo distinto, así que el MDC necesita propagación explícita, y el código es más difícil de leer y probar. El código bloqueante sobre un pool de hilos acotado da suficiente throughput para esta carga limitada por I/O con código simple. |
| **Hilos virtuales** | El despliegue corre en Java 21. Ahí, un hilo virtual que se bloquea dentro de un bloque `synchronized`, o en una llamada nativa, fija (pin) su hilo portador. Con 2 CPU hay solo 2 portadores, así que dos hilos fijados en cualquier librería (SDK de Azure, cliente REST, logging) frenarían el pod entero. El JEP 491 elimina el caso de `synchronized` recién desde Java 24. En Java 24 o posterior, volver a usarlos significa cambiar una línea en `onStart`, a `Executors.newThreadPerTaskExecutor(Thread.ofVirtual()...)`. |
| **Azure Functions o escalado solo con KEDA** | Son decisiones de plataforma, no diseños de consumidor. Functions es un runtime distinto. KEDA complementa este consumidor escalando réplicas según el largo de la cola. |
