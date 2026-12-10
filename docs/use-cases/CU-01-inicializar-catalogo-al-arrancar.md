# CU-01: Inicializar el catálogo al arrancar

## Objetivo

Que el servicio, al iniciar, quede con una copia local utilizable y al día sin esperar a que llegue
una notificación de Kafka: si la base está vacía la construye con un snapshot; si ya tiene datos,
verifica que su versión no haya quedado atrás de la publicada por la cátedra.

## Actores

- **Principal:** Arranque del servicio.
- **Secundarios:** API REST de la cátedra y Redis de la cátedra, a través de CU-03 (que, según
  el caso, corre CU-02 o CU-04).

## Disparador

El servicio de catálogo termina de iniciar (primer arranque o reinicio).

## Precondiciones

- La base PostgreSQL propia está disponible y las migraciones están aplicadas.
- La configuración de integración (URL de la API, JWT técnico, credenciales de Redis, topic de
  Kafka) está cargada desde variables de entorno.

## Flujo principal

1. El servicio arranca y lee la versión de catálogo guardada localmente.
2. Ejecuta **CU-03 Incorporar cambios del catálogo** con el disparador "arranque". Si **no hay
   versión local** (base vacía), CU-03 va directo a **CU-02 Ejecutar la sincronización
   completa**, sin leer Redis, y continúa en el paso 4.
3. Si **hay versión local**, CU-03 la compara con la de Redis y aplica lo que falte, por
   incremental o por snapshot.
4. Registra el resultado en el estado de sincronización (consultable por CU-09).
5. El servicio queda atendiendo búsquedas, consultas de agenda y notificaciones de Kafka.

## Flujos alternativos

- **2a. El snapshot falla** (cátedra no disponible, timeout, credencial inválida): CU-02, que
  corre dentro de CU-03, termina sin cambios y deja el error registrado. El servicio **igual
  queda levantado**: mientras la base esté vacía, las consultas de CU-05, CU-06 y CU-07
  responden `503` (DP-03). La comprobación periódica de versión (disparador de CU-03, DP-04)
  vuelve a intentarlo, porque "sin versión local" siempre deriva en snapshot.
- **3a. Redis no disponible:** CU-03 agota sus reintentos (DP-08), registra el error y el servicio
  sigue atendiendo con la copia local existente. La comprobación periódica reintentará más tarde.
- **3b. Llega un `CatalogUpdated` mientras corre el arranque:** la exclusión mutua (DP-09) hace
  que el aviso espere; al entrar, vuelve a comparar versiones y normalmente ya no tiene nada que
  aplicar. **Si vence la comprobación periódica**, no espera: esa pasada se saltea sin registrar
  nada, porque el arranque ya está comparando versiones, y la próxima vuelve a intentar.

## Postcondiciones

- **De éxito:** la base local contiene la copia del catálogo y la versión local coincide con la
  última versión que se pudo verificar contra la cátedra. El estado de sincronización refleja el
  resultado.
- **De fallo:** la copia local queda exactamente como estaba antes del arranque (o vacía si nunca
  hubo snapshot), la versión local no avanzó y el error queda registrado en el estado de
  sincronización. El servicio sigue levantado.

## Decisiones del proyecto

- **DP-03:** con la base vacía, las consultas responden `503`; con datos, se sirve la última
  copia confirmada. Ver CU-05.
- **DP-04:** el arranque no tiene un flujo propio: con o sin versión local, es siempre uno de los
  disparadores de CU-03, que reutiliza la misma lógica e idempotencia.
- **DP-09:** una sola incorporación de cambios a la vez. Ver CU-03.

## Implementación (issue #35)

CU-01 no elige el camino: corre siempre **CU-03 con el disparador `STARTUP`**
(`IncorporateChangesUseCase`), que es el único lugar con la regla. Sin versión local, CU-03 va
directo a CU-02 sin leer Redis (paso 2); con versión, compara con la publicada en Redis y aplica lo
que falte por incremental o por snapshot (paso 3). Así, un servicio que estuvo apagado mientras la
cátedra publicaba se pone al día al arrancar igual que con un aviso de Kafka.

- Corre en el `taskExecutor` de JHipster, para no frenar el readiness, y fuera de toda transacción
  (CU-03 y CU-02 son `Propagation.NEVER`).
- Toma la exclusión esperando (DP-09) y lee la versión **adentro** (`LocalVersionReader`). Si la base
  no responde al leerla, no intenta nada y registra `DATABASE_UNAVAILABLE` con un texto fijo.
- Un fallo nunca tumba el arranque: lo esperado ya queda registrado por CU-03 o CU-02, y lo
  inesperado lo atrapa `StartupSyncTrigger` y va al log.
- Se apaga con `sync.startup.enabled=false` (`SYNC_STARTUP_ENABLED`), como en `src/test`.

| Flujo | Resultado | `sync_status` |
| --- | --- | --- |
| 2. Base vacía | Snapshot por REST, sin leer Redis | `SNAPSHOT`, `STARTUP` |
| 2a. El snapshot falla | Sin copia; las consultas dan `503` con `Retry-After` | El error de CU-02; la periódica lo vuelve a intentar |
| 3. Copia atrasada | Incremental (o snapshot si hay discontinuidad) | `INCREMENTAL` o `SNAPSHOT`, `STARTUP`; `remoteVersion` |
| 3. Copia al día | Sin cambios | Solo `remoteVersion` |
| 3a. Redis no disponible | Sigue la copia guardada | `REDIS_UNAVAILABLE`; la periódica recupera el atraso |
| Espera de la exclusión vencida | Sin cambios | `LOCK_TIMEOUT` |

## Respaldo en las consignas

- Enunciado §6.1: snapshot "cuando inicialice una base local vacía".
- Enunciado §8: comportamiento correcto ante "reinicio de los servicios con operaciones
  pendientes" e "interrupción temporal de la conexión con el servicio central".
- Contrato §14.2 y §16: la comparación de versiones permite detectar y recuperar el atraso.
