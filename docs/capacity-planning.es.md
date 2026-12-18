# Planificación de capacidad y autoescalado

> Versión en inglés: [capacity-planning.md](capacity-planning.md)

Cómo estimar los recursos y el número de réplicas que necesita este worker, y cómo configurar el autoescalado según el backlog de la cola.

El método en una frase: **mide un pod, calcula su throughput con la ley de Little, deriva las réplicas a partir de la tasa de llegada o del backlog que debes drenar, y deja que KEDA escale según el largo de la cola dentro de los límites que fijan Azure y la API downstream.**

> Azure Storage Queue es una **cola**, no un **tópico**. Cada mensaje lo procesa exactamente un consumidor, y cualquier número de réplicas puede competir por la misma cola. En un tópico de Kafka, en cambio, el paralelismo está limitado por el número de particiones. Las fórmulas de aquí son para colas; Kafka necesita un dimensionamiento basado en particiones.

## 1. Por qué esta carga escala con la concurrencia y no con la CPU

Cada mensaje pasa casi todo su tiempo **esperando**: la API REST de saludos, la publicación en `queue02` y la eliminación en `queue01`. El trabajo de CPU por mensaje (JSON, TLS, logging) es de unos pocos milisegundos.

Dos consecuencias determinan todo lo que sigue:

- **Más CPU no hace un mensaje más rápido.** Esperar una llamada REST no consume CPU. El throughput crece al procesar **más mensajes al mismo tiempo** (`worker.concurrency`), no al darle más núcleos al pod.
- **Autoescalar por CPU es la señal equivocada.** El backlog puede crecer a millones de mensajes mientras la CPU se mantiene en 20%, porque el pod está ocupado esperando. Escala por el **largo de la cola**.

## 2. El throughput de un pod

### 2.1 Ley de Little

Para un sistema en estado estable, el número de elementos en proceso es igual a la tasa de llegada multiplicada por el tiempo que cada elemento pasa dentro:

```
L = λ × W
```

Aplicada a un pod, con `L = worker.concurrency` mensajes en curso en todo momento:

```
C_pod = concurrency / W          (messages per second)
```

- `W`: tiempo promedio de procesamiento de un mensaje de principio a fin (llamada REST + publicación + eliminación), medido bajo carga.
- `C_pod`: throughput máximo de un pod, siempre que nada más se sature antes.

### 2.2 Qué más puede saturarse primero

`C_pod = concurrency / W` es válido solo mientras todos estos recursos se mantengan por debajo de sus límites:

| Recurso | Verificación | Límite típico |
|---|---|---|
| CPU | `C_pod × t_cpu ≤ 0.7 × cores × 1000` | `t_cpu` = milisegundos de CPU por mensaje. Deja 30% de margen para el GC y los picos. |
| API REST downstream | `C_pod × replicas ≤ API capacity` | Límites de tasa, tamaño del pool de conexiones, su propia latencia creciendo bajo carga |
| Cola de Azure | Total de mensajes por segundo entre todas las réplicas | 2,000 msg/s por cola, 20,000 msg/s por cuenta de almacenamiento (mensajes de 1 KiB) |
| Poller | Una llamada de recepción devuelve como máximo 32 mensajes | Aproximadamente `32 / receive_latency`. Con 30 ms por recepción, cerca de 1,000 msg/s por pod, muy por encima de `C_pod` aquí |
| Visibility timeout | `W_p99 < worker.visibility-timeout` | Si `W` crece bajo carga, los mensajes reaparecen mientras aún están en proceso y se procesan dos veces |
| Hilos worker | Un hilo de plataforma por unidad de `concurrency` | Está bien hasta unos cientos de hilos en 1.5 GiB. Más allá, agrega réplicas (en Java 21 no se usan hilos virtuales) |

### 2.3 Ejemplo resuelto

Los números de abajo son **supuestos con fines ilustrativos**. Reemplázalos con mediciones (sección 3).

| Dato | Valor |
|---|---|
| Latencia de la llamada REST | 100 ms |
| Publicación en `queue02` | 20 ms |
| Eliminación de `queue01` | 20 ms |
| Otros costos adicionales | 10 ms |
| **W** | **150 ms** |
| **t_cpu** | **5 ms de CPU por mensaje** |
| Pod | 2 CPU |

| `concurrency` | `C_pod` = concurrency / 0.150 s | CPU usada = C_pod × 5 ms | Utilización de CPU en 2 núcleos |
|---|---|---|---|
| 16 (por defecto) | 107 msg/s | 0.53 núcleos | 27% |
| 32 | 213 msg/s | 1.07 núcleos | 53% |
| 48 | 320 msg/s | 1.60 núcleos | 80% (por encima del objetivo de 70%) |

Cómo leer la tabla: con el valor por defecto `concurrency=16`, las 2 CPU están en su mayoría ociosas. Subir `concurrency` a 32 duplica el throughput **con el mismo tamaño de pod**. En este ejemplo, subirla más saturaría la CPU antes que la cola, así que 32 es el valor correcto para un pod de 2 CPU.

Regla práctica: **sube la concurrencia hasta que la CPU llegue a cerca de 70%, `W` empiece a crecer o la API downstream empiece a rechazar. Solo entonces agrega réplicas.**

## 3. Mide antes de dimensionar

Las estimaciones son un punto de partida. Los valores reales de `W` y `t_cpu` salen de una prueba de carga.

### 3.1 Métricas que necesita el worker

El worker todavía no publica métricas. Antes de la prueba de carga, agrega `quarkus-micrometer-registry-prometheus` y registra:

- Un timer para el tiempo de procesamiento de cada mensaje (`W`, con p50, p95 y p99).
- Contadores de mensajes procesados, fallidos y descartados (poison).
- Un gauge para los mensajes en curso (`concurrency - permits.availablePermits()`).

Observa también el uso de CPU y memoria del pod (desde las métricas de Kubernetes) y el largo de la cola (desde Azure Monitor o KEDA).

### 3.2 Procedimiento de la prueba de carga

Ejecútala contra una **cuenta de Azure Storage real**, no contra Azurite. Azurite sirve para pruebas funcionales, pero su latencia no dice nada sobre producción.

1. Despliega **una** réplica con recursos similares a los de producción y la API downstream real, o un stub con latencia realista.
2. Precarga un backlog lo bastante grande para correr varios minutos, por ejemplo 50,000 mensajes. Una llamada a `az` por mensaje es demasiado lenta para esto; envíalos en paralelo con `curl` y un token SAS, como muestra [load-testing.es.md](load-testing.es.md#33-carga-la-cola).
3. Empieza con `worker.concurrency=16` y mide el throughput estable (`C_pod`), `W` (p50, p99), CPU y memoria.
4. Repite con 32, 48, 64... Detente cuando ocurra lo primero de esto: CPU por encima de 70%, `W` p99 creciendo más de 20% aproximadamente, o errores de la API downstream.
5. Conserva el último valor bueno. Esa es tu `concurrency` y tu `C_pod` medido.
6. Deriva `t_cpu = CPU cores used / C_pod`. Verifica que `visibility-timeout` se mantenga muy por encima de `W_p99` (de 2 a 3 veces es un margen razonable).

## 4. Cuántas réplicas

Dos preguntas distintas necesitan dos fórmulas distintas.

### 4.1 Carga estable: los mensajes siguen llegando a una tasa λ

Dimensiona para la tasa de llegada con margen (objetivo de 70% de utilización para que las ráfagas no formen un backlog):

```
replicas = ceil( λ / (0.7 × C_pod) )
```

Ejemplo: 300 msg/s de llegada y `C_pod = 213` dan `ceil(300 / 149) = 3` réplicas.

Si `λ` es mayor de lo que un pod puede manejar **y** sigues agregando réplicas, revisa el techo global de la sección 4.3.

### 4.2 Ráfaga: un backlog de N mensajes debe drenarse en T segundos

```
replicas = ceil( N / (T × C_pod) )
```

Para **1,000 mensajes** con `C_pod = 213 msg/s` (concurrency 32):

| Objetivo de drenado T | Réplicas | Tiempo real de drenado |
|---|---|---|
| 10 s | `ceil(1000 / 2130)` = 1 | cerca de 4.7 s |
| 2 s | `ceil(1000 / 426)` = 3 | cerca de 1.6 s |

**1,000 mensajes es un backlog pequeño** para este worker. Un solo pod bien ajustado lo drena en unos 5 segundos. Agregar pods para eso no tiene sentido, y el autoescalado tampoco, por el tiempo de reacción que se explica abajo.

### 4.3 Límite superior: réplicas que realmente ayudan

Pasado cierto punto, más réplicas solo agregan costo y presión sobre límites compartidos:

```
max_replicas = floor( min(queue_limit, api_limit) / C_pod )
```

- `queue_limit`: 2,000 msg/s para una cola. Cada mensaje también cuesta un delete en `queue01` y un put en `queue02`; ambas colas comparten el límite de 20,000 msg/s de la cuenta de almacenamiento.
- `api_limit`: cuántas solicitudes por segundo acepta la API de saludos.

Ejemplo: con `C_pod = 213` y una API que acepta 1,000 req/s, `floor(1000 / 213) = 4`. Una quinta réplica solo produciría errores y reintentos.

### 4.4 Tiempo de reacción del autoescalado

Una réplica nueva no ayuda de inmediato:

| Paso | Tiempo típico |
|---|---|
| KEDA consulta el largo de la cola (`pollingInterval`) | hasta 30 s (por defecto) |
| El HPA calcula y aplica el nuevo número de réplicas | unos pocos segundos |
| Programación del pod y descarga de la imagen | de 5 a 60 s (mucho menos si la imagen ya está en caché en el nodo) |
| Arranque de la JVM (Quarkus) | de 1 a 3 s |
| **Total** | **aproximadamente de 30 a 90 s** |

Por eso, una ráfaga que un solo pod drena en menos de un minuto aproximadamente termina antes de que lleguen las nuevas réplicas. **Dimensiona `minReplicaCount` para tus ráfagas normales y usa el autoescalado para el crecimiento sostenido.**

## 5. Recursos del pod

El proyecto define **2 CPU y 1.5 GiB** por pod. Así se aplica y se valida ese dimensionamiento.

### 5.1 Requests y limits de Kubernetes

```yaml
resources:
  requests:
    cpu: "2"
    memory: 1536Mi
  limits:
    memory: 1536Mi        # memory limit = request: predictable, no overcommit
    # no CPU limit: avoids CFS throttling that adds latency spikes
```

- **Memoria: limit igual al request.** Excederlo mata el pod (OOMKilled), así que el scheduler debe reservar exactamente lo que el pod puede usar.
- **CPU: solo request, sin limit** es una práctica común para servicios sensibles a la latencia. Un limit de CPU estrangula (throttle) al pod en períodos de 100 ms incluso cuando el nodo tiene núcleos ociosos. Si tu plataforma exige limits de CPU, define el limit igual al request.

### 5.2 Configuración de la JVM que debe coincidir con el contenedor

```
JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:ActiveProcessorCount=2"
```

- **`MaxRAMPercentage=75`**: el heap por defecto de la JVM es solo 25% de la memoria del contenedor, que serían unos 384 MiB de 1.5 GiB. El 75% deja espacio para metaspace, stacks de hilos, buffers directos y el cliente HTTP del JDK. Algunas imágenes base, como las imágenes de Red Hat OpenJDK que usa Quarkus, ya definen su propio porcentaje; revisa `-XX:+PrintFlagsFinal` una vez.
- **`ActiveProcessorCount=2`**: la JVM dimensiona los hilos del GC, el common pool y otros pools internos según la cantidad de CPU que detecta. Con un limit de CPU, lee ese limit. **Sin un limit de CPU puede ver todos los núcleos del nodo**, por ejemplo 16, y sobredimensionar todos los pools. Fíjala al valor del request.

### 5.3 ¿Son 2 CPU y 1.5 GiB el tamaño correcto?

Mide y luego decide:

- **CPU:** si la prueba de carga muestra la CPU muy por debajo de 70% en la concurrencia donde `W` empieza a crecer, el pod está sobredimensionado en CPU. Dos pods más pequeños (por ejemplo, 1 CPU cada uno) dan el mismo throughput con mejor disponibilidad y pasos de escalado más finos.
- **Memoria:** la memoria por mensaje en curso es mínima (los mensajes miden como máximo 64 KiB). Revisa el RSS del pod bajo carga. Si se mantiene muy por debajo de 1.5 GiB, reduce el request; cada réplica reserva esa memoria en un nodo.
- **Pods más grandes o más pods:** cada JVM tiene una base fija (heap, metaspace, hilos, pools de conexiones). Pocos pods grandes desperdician menos en esa base; muchos pods pequeños escalan con más suavidad y resisten mejor la pérdida de un nodo. Para un worker limitado por I/O como este, **varios pods medianos** suelen ser el mejor equilibrio.

## 6. Autoescalado con KEDA

KEDA (Kubernetes Event-driven Autoscaling) lee el largo de la cola y maneja el HPA. Su scaler `azure-queue` calcula:

```
desired_replicas = ceil( queue_length / queueLength )
```

donde `queueLength` es el **número objetivo de mensajes por réplica**, no un umbral.

### 6.1 Elegir `queueLength`

El valor por defecto es **5**. Para este worker es demasiado bajo: 1,000 mensajes pedirían 200 réplicas.

Defínelo como el backlog que una réplica puede drenar dentro de tu demora aceptable:

```
queueLength = C_pod × T_target
```

Ejemplo: `C_pod = 213` y `T_target = 10 s` dan `queueLength ≈ 2000`. Con 10,000 mensajes esperando, KEDA pide `ceil(10000 / 2000) = 5` réplicas, sujeto a `maxReplicaCount`.

`queueLengthStrategy: all` (el valor por defecto) también cuenta los mensajes ocultos en curso. Es lo que queremos: mientras las réplicas están ocupadas procesando, el backlog no se considera terminado, así que KEDA no reduce réplicas demasiado pronto.

### 6.2 Manifiestos de ejemplo

Cadena de conexión desde un Secret de Kubernetes (lo más simple). En producción, prefiere workload identity (`podIdentity.provider: azure-workload`), para no guardar ninguna clave en el clúster.

```yaml
apiVersion: v1
kind: Secret
metadata:
  name: queue01-storage
type: Opaque
stringData:
  connection: "<storage account connection string>"
---
apiVersion: keda.sh/v1alpha1
kind: TriggerAuthentication
metadata:
  name: queue01-auth
spec:
  secretTargetRef:
    - parameter: connection
      name: queue01-storage
      key: connection
---
apiVersion: keda.sh/v1alpha1
kind: ScaledObject
metadata:
  name: poc-azure-queue
spec:
  scaleTargetRef:
    name: poc-azure-queue            # the Deployment
  minReplicaCount: 2                 # covers normal bursts and survives losing one pod
  maxReplicaCount: 4                 # from section 4.3: floor(min(queue, API limit) / C_pod)
  pollingInterval: 15                # seconds between queue length checks (default 30)
  cooldownPeriod: 300                # only used when scaling to zero
  advanced:
    horizontalPodAutoscalerConfig:
      behavior:
        scaleDown:
          stabilizationWindowSeconds: 300   # avoid flapping after a burst
          policies:
            - type: Pods
              value: 1
              periodSeconds: 60             # remove at most one pod per minute
        scaleUp:
          stabilizationWindowSeconds: 0     # react immediately to growth
  triggers:
    - type: azure-queue
      metadata:
        queueName: queue01
        queueLength: "2000"          # C_pod × T_target, see 6.1
        queueLengthStrategy: all
      authenticationRef:
        name: queue01-auth
```

### 6.3 Configuración del Deployment compatible con el escalado

```yaml
spec:
  template:
    spec:
      terminationGracePeriodSeconds: 30     # must exceed worker.shutdown-grace-period (20 s)
      containers:
        - name: poc-azure-queue
          ports:
            - name: management
              containerPort: 9000           # health probes only; the worker has no HTTP API
          livenessProbe:
            httpGet:
              path: /q/health/live
              port: management
            periodSeconds: 10
            failureThreshold: 3
          readinessProbe:
            httpGet:
              path: /q/health/ready
              port: management
            periodSeconds: 10
            failureThreshold: 3
```

El liveness reinicia el pod solo cuando el poller está muerto o detenido, nunca porque Azure no responda. El readiness pasa a `DOWN` mientras las recepciones fallan, lo que pausa un despliegue gradual en lugar de reemplazar pods sanos por pods rotos. Consulta [el diseño del consumidor, sección 3.7](azure-queue-consumer.es.md#37-sondas-de-salud-status).

Cuando KEDA reduce réplicas, Kubernetes envía `SIGTERM`. El consumidor deja de hacer polling, termina los mensajes en curso dentro de `worker.shutdown-grace-period` y finaliza. Todo lo que quede sin terminar lo vuelve a entregar Azure tras su visibility timeout, así que reducir réplicas nunca pierde mensajes. Mantén `terminationGracePeriodSeconds` por encima del período de gracia, o Kubernetes mata el pod a mitad del drenado.

### 6.4 Escalar a cero

`minReplicaCount: 0` elimina todos los pods cuando la cola está vacía. Ahorra el costo del polling en reposo (unas 43,200 llamadas de recepción por pod por día con el backoff por defecto de 2 s) y los recursos reservados. El compromiso es la latencia: el primer mensaje espera la siguiente verificación de KEDA más el arranque de un pod, normalmente de 30 a 90 segundos. Úsalo solo si esa demora es aceptable.

## 7. Lista de verificación

1. Agrega métricas de tiempo de procesamiento, contadores y mensajes en curso.
2. Haz una prueba de carga de un pod contra Azure real: encuentra el mejor `worker.concurrency` y luego registra `W`, `t_cpu` y `C_pod`.
3. Define `visibility-timeout` en 2 o 3 veces `W_p99`.
4. Valida el tamaño del pod: CPU como máximo 70% en el pico, memoria muy por debajo del limit. Define `MaxRAMPercentage` y `ActiveProcessorCount`.
5. `minReplicaCount`: suficiente para las ráfagas normales (sección 4.2), al menos 2 por disponibilidad.
6. `maxReplicaCount`: `floor(min(queue limit, API limit) / C_pod)` (sección 4.3).
7. `queueLength` de KEDA = `C_pod × T_target`, no el 5 por defecto.
8. `terminationGracePeriodSeconds` por encima de `worker.shutdown-grace-period`.
9. Sondas de liveness y readiness en el puerto de administración (9000).
10. Vuelve a medir cada vez que cambie la latencia downstream, el tamaño del mensaje o el tamaño del pod.

## Referencias

- [Scalability and performance targets for Queue Storage](https://learn.microsoft.com/en-us/azure/storage/queues/scalability-targets)
- [Performance and scalability checklist for Queue Storage](https://learn.microsoft.com/en-us/azure/storage/queues/storage-performance-checklist)
- [KEDA Azure Storage Queue scaler](https://keda.sh/docs/latest/scalers/azure-storage-queue/)
