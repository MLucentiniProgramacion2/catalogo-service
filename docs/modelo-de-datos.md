# Modelo de datos del servicio de catálogo

Qué guarda este servicio, en qué tablas, con qué reglas, y qué datos **no** son suyos. Cubre el punto del
enunciado §12 "el modelo de datos de cada servicio y la delimitación de su propiedad". Cómo se llena y se mantiene
la copia (snapshot, incremental, idempotencia) está en [`sincronizacion.md`](sincronizacion.md).

La base es una PostgreSQL propia (`catalogo`, usuario `catalogo_app`, [ADR 0001](adr/0001-postgresql.md)), sin
permisos sobre la de turnos. El esquema lo crea Liquibase ([ADR 0002](adr/0002-liquibase.md)) y Hibernate solo lo
valida (`ddl-auto: validate`).

## 1. Las tablas

```mermaid
erDiagram
    professional_category ||--o{ professional : "agrupa (category_id)"
    professional ||--o{ weekly_schedule : "atiende en (professional_id)"

    professional_category {
        bigint id PK "ID de la cátedra"
        text name
        text description "opcional"
        boolean enabled "false = baja lógica"
    }
    professional {
        bigint id PK "ID de la cátedra"
        bigint category_id FK
        text first_name
        text last_name
        boolean enabled "false = baja lógica"
    }
    weekly_schedule {
        bigint id PK "ID de la cátedra"
        bigint professional_id FK
        varchar day_of_week "MONDAY a SUNDAY"
        time start_time "hora local"
        time end_time "hora local"
        integer slot_duration_minutes
        boolean enabled "false = baja lógica"
    }
    sync_status {
        smallint id PK "siempre 1"
        bigint local_version "NULL = sin datos"
        bigint remote_version
    }
    processed_event {
        text event_id PK "DP-07"
        bigint new_version
        timestamp processed_at
    }
```

| Tabla | De quién | Changelog | Para qué |
| --- | --- | --- | --- |
| `professional_category` | feature `catalog` | `catalog/001-professional-category.xml` | La copia local de las categorías de la cátedra |
| `professional` | feature `catalog` | `catalog/002-professional.xml` | La copia local de los profesionales |
| `weekly_schedule` | feature `catalog` | `catalog/003-weekly-schedule.xml` | La copia local de los horarios semanales |
| `sync_status` | feature `sync` | `sync/001-sync-status.xml` | La versión aplicada y el estado de la sincronización (CU-09), en una sola fila |
| `processed_event` | feature `sync` | `sync/002-processed-event.xml` | Los `eventId` de `CatalogUpdated` ya procesados (idempotencia, DP-07) |

Los changelogs de las features están en `config/liquibase/changelog/catalog/` y `changelog/sync/`, uno por tabla y
en XML, incluidos uno por uno en `master.xml` en el orden que exigen las claves foráneas. Un changeset aplicado no
se edita: una corrección va en uno nuevo.

**No hay tablas de usuarios.** El changeset `00000000000001` de JHipster está vacío: los usuarios son de turnos y
el catálogo solo valida el JWT ([ADR 0003](adr/0003-validacion-jwt.md)). De JHipster queda la secuencia
`sequence_generator`, que no usa ninguna entidad (todos los IDs vienen de la cátedra), y `jhi_date_time_wrapper`,
que solo existe en el contexto `test`.

## 2. Las columnas

### La copia del catálogo

Las tres tablas guardan **todo** lo que informa la cátedra, también lo deshabilitado: las bajas son lógicas
(`enabled = false`, contrato §14.4) y la búsqueda decide qué mostrar.

| Columna | Tipo | Qué es |
| --- | --- | --- |
| `id` | `bigint` | El ID de la cátedra. No se genera: es la clave para cruzar con Redis y con turnos |
| `professional.category_id`, `weekly_schedule.professional_id` | `bigint` FK | La referencia a la categoría o al profesional |
| `name`, `description`, `first_name`, `last_name` | `text` | Los textos de la cátedra. `text` porque el contrato no fija largos; solo `description` puede faltar |
| `day_of_week` | `varchar(9)` | `MONDAY` a `SUNDAY` (`@Enumerated(STRING)`) |
| `start_time`, `end_time` | `time` | Horas **locales** de atención, sin zona (contrato §4) |
| `slot_duration_minutes` | `integer` | La duración de cada turno |
| `enabled` | `boolean` | `false` = baja lógica |
| `created_at`, `updated_at` | `timestamp` | Los instantes que informa la cátedra, en UTC |

Los instantes se guardan en UTC (`hibernate.jdbc.time_zone: UTC` y `hibernate.type.preferred_instant_jdbc_type:
TIMESTAMP`); las horas, sin convertir de zona (`@JdbcTypeCode(SqlTypes.LOCAL_TIME)` en `WeeklyScheduleEntity`), y
las consultas que las comparan mandan el valor con `cast`. Sin eso, Hibernate corría las horas de la zona de la JVM
a UTC (encontrado contra la cátedra real, #27).

**Cómo se escribe:** el snapshot (CU-02) borra las tres tablas con un `DELETE` cada una (no `TRUNCATE`, que
bloquearía las lecturas) y vuelve a insertar todo, en la misma transacción que la versión: mientras tanto, las
consultas siguen viendo la copia anterior (DP-03). El incremental (CU-04) hace un `merge` por entidad, sin borrar
nada, en una transacción por versión. El detalle está en [`sincronizacion.md`](sincronizacion.md).

### `sync_status`

Una sola fila (`id = 1`), creada por el mismo changeset con todo en `NULL` ("sin datos"): el código solo la
actualiza.

| Grupo | Columnas | Qué es |
| --- | --- | --- |
| Último éxito | `local_version` (`bigint`), `last_success_at`, `last_success_path` (`SNAPSHOT` o `INCREMENTAL`), `last_success_trigger` (`KAFKA`, `STARTUP`, `PERIODIC` o `MANUAL`) | La versión aplicada: la que se compara con la de Redis |
| Versión remota | `remote_version`, `remote_version_checked_at` | La última `currentVersion` leída de la metadata de Redis |
| Último error | `last_error_at`, `last_error_type`, `last_error_description` | El último error de sincronización. La descripción es un texto fijo, sin hosts ni tokens: se le muestra a los usuarios |

Los tipos (`*_path`, `*_trigger`, `*_type`) van como texto sin CHECK: los valores son propios y agregar uno no
tiene que requerir una migración. Se escribe con `@DynamicUpdate` y con la lectura y el guardado en la misma
transacción (#29). "En curso" no se guarda: sale de la exclusión en memoria (DP-09).

### `processed_event`

| Columna | Tipo | Qué es |
| --- | --- | --- |
| `event_id` | `text` PK | El `eventId` del aviso. `text` porque el contrato no fija su largo |
| `new_version` | `bigint` | La `newVersion` que anunciaba el aviso; la aplicada queda en `sync_status` |
| `processed_at` | `timestamp` | Cuándo se procesó |

Se registra con `insert ... on conflict do nothing`, en la misma transacción que los datos (DP-07).

### Restricciones e índices

La base valida solo lo que garantiza el contrato con la cátedra: si rechazara un dato real, fallaría el snapshot
entero.

| Restricción o índice | Qué asegura |
| --- | --- |
| `pk_professional_category`, `pk_professional`, `pk_weekly_schedule` (`id`) | Una fila por ID de la cátedra |
| `fk_professional_category`, `fk_weekly_schedule_professional` | Ningún profesional sin su categoría ni horario sin su profesional. El incremental lo verifica antes contra la copia y, si falta una referencia, va al snapshot: la FK nunca corta una sincronización |
| `ck_weekly_schedule_day_of_week` | Solo los siete días del contrato. Es el único CHECK de la copia: no se exige `start_time < end_time` ni `slot_duration_minutes > 0` porque el contrato no lo garantiza |
| `pk_sync_status` (`id`), `ck_sync_status_single_row` (`id = 1`) | Una sola fila de estado: la base rechaza una segunda |
| `pk_processed_event` (`event_id`) | Un aviso se registra una sola vez |
| `idx_professional_category_id` | El filtro por categoría de la búsqueda (CU-05). PostgreSQL no indexa solo las claves foráneas |
| `idx_weekly_schedule_professional_day` | Sobre `(professional_id, day_of_week)`: cubre la clave foránea y el filtro de disponibilidad de la búsqueda (CU-05) |

Todas las columnas de la copia son `NOT NULL` salvo `description`. Las de `sync_status`, salvo `id`, admiten `NULL`.

Comprobado el 9/12 contra la base en marcha (`information_schema` y `pg_constraint`): las cinco tablas, sus columnas,
tipos y restricciones coinciden con los changelogs.

## 3. La propiedad: qué es de quién

| Dato | Dueño | Cómo lo obtiene el catálogo | Qué guarda el catálogo |
| --- | --- | --- | --- |
| Categorías, profesionales y horarios semanales | **cátedra** (fuente de verdad) | Snapshot por REST (`GET /api/synchronization/snapshot`) e incremental por Redis, avisado por Kafka ([`sincronizacion.md`](sincronizacion.md)) | La copia completa, con las bajas lógicas. Es del catálogo **como copia**: nadie la edita acá |
| La versión aplicada y el estado de la sincronización | **catálogo** | Es suyo | `sync_status` |
| Los avisos ya procesados | **catálogo** | Es suyo | `processed_event` |
| Usuarios, contraseñas y roles | **turnos** | El catálogo solo valida el JWT con la clave compartida ([ADR 0003](adr/0003-validacion-jwt.md)) | Nada |
| Procesos de reserva, holds y reservas | **turnos** y la **cátedra** | No los necesita | Nada |

Hacia afuera, el catálogo sirve su copia y nunca le pregunta a la cátedra por cada consulta:

- **A la app** (con el JWT del usuario, DP-02): la búsqueda de profesionales (CU-05), las categorías (CU-06) y el
  estado de la sincronización (CU-09).
- **A turnos** (con el token técnico de servicio, DP-06): la agenda vigente de un profesional (CU-07,
  `GET /api/service/professionals/{id}/agenda`), solo con los horarios habilitados. Turnos no guarda una réplica:
  la pide en cada consulta y cada reserva. El contrato está en
  [contratos entre servicios](https://github.com/MLucentiniProgramacion2/DOCUMENTACION/blob/main/CONTRATOS_ENTRE_SERVICIOS.md).

Ninguno de los dos servicios tiene acceso a la base del otro.

## 4. Datos sensibles

- **No guarda datos de usuarios**: ni logins, ni contraseñas, ni datos de pacientes.
- **Ningún token ni credencial va a la base**: el JWT técnico de la cátedra y la contraseña de Redis se cargan por
  variables de entorno, y el JWT del usuario y el de servicio solo se validan.
- **`last_error_description`** es un texto fijo o el mensaje de un puerto, sin nombres de clases, hosts ni tokens: el
  detalle va solo al log (#29).
- Los nombres de los profesionales son datos públicos del catálogo de la cátedra.

## 5. Límites conocidos

- **`processed_event` crece sin límite** (DP-07, mejora futura): un registro por aviso. El 9/12 tenía 848 filas; la
  copia, 8 categorías, 24 profesionales y 44 horarios.
- **Sin índice sobre los nombres:** la búsqueda por nombre es un `like '%texto%'` sobre nombre y apellido, que un
  índice común no acelera. Las consultas de la búsqueda no se midieron con `EXPLAIN`.
- **La copia puede ir atrasada** hasta un intervalo de la comprobación periódica si se pierde un aviso
  ([`sincronizacion.md`](sincronizacion.md) §11). No habilita reservas inválidas: la cátedra valida el turno al crear
  el hold.
