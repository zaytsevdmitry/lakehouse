# Kafka-source Spark processor bodies

Two `ProcessorBody` implementations ingest Kafka topics through the
[`yarina-spark-kafka-catalog`](../../yarina-spark-kafka-catalog/doc/README.md) and write the result
to an Iceberg-style target table with the configured `getMergeDML()` template:

| Spring bean name | Class | Use case |
|------------------|-------|----------|
| `continuousKafkaSparkTaskProcessorBody` | [`ContinuousKafkaSparkTaskProcessorBody.java`](../src/main/java/org/yarina/taskexecutor/spark/dataset/datasourcemanipulator/body/ContinuousKafkaSparkTaskProcessorBody.java) | Long-running stream split into bounded micro-batches; the run stops after `maxIterations` successful batches. |
| `timeBasedKafkaSparkTaskProcessorBody` | [`TimeBasedKafkaSparkTaskProcessorBody.java`](../src/main/java/org/yarina/taskexecutor/spark/dataset/datasourcemanipulator/body/TimeBasedKafkaSparkTaskProcessorBody.java) | One batch read of a time interval supplied by the scheduler in `intervalStartDateTime` / `intervalEndDateTime`. |

Both bodies share the same contract as every other body: `run(ScheduledTaskDTO)` receives the
already-resolved `SourceConfDTO` via `ConfigRestClientApi`, and the Spark session is injected once
when the bean is created. They do **not** know whether they were invoked by a scheduler task or by a
streaming service, and they never call `spark.stop()`.

> Kafka **targets** are not supported by these bodies. To append to Kafka use
> [`AppendSQLProcessorBody`](../../yarina-task-executor-api/src/main/java/org/yarina/taskexecutor/api/processor/body/sql/AppendSQLProcessorBody.java)
> with a plain `INSERT INTO mykafka.<topic> ...`. There is no `StreamingMergeProcessorBody`.

---

## 1. Prerequisites and source discovery

Kafka topics are **not** selected by a task argument. Resolution is always:

1. `ScheduledTaskDTO.dataSetKeyName` is the **target** dataset (the dataset being changed). Find it in
   `SourceConfDTO.dataSets`.
2. Read `DataSetDTO.sources` of that target. Its keys are source dataset key names.
3. Find each key in `SourceConfDTO.dataSets`.
4. Resolve `DataSetDTO.dataSourceKeyName` in `SourceConfDTO.dataSources` and keep only datasets whose
   `DataSourceDTO.dataSourceType` is `kafka`. These are the topic datasets; there may be several.
   Non-Kafka sources are ignored.

```yaml
dataSets:
  orders_dds:                       # ScheduledTaskDTO.dataSetKeyName
    sources:
      orders_kafka: {}              # topic dataset
      refunds_kafka: {}             # a second topic is allowed
  orders_kafka:
    dataSourceKeyName: mykafka      # DataSourceDTO.keyName, dataSourceType: kafka
    tableName: orders               # Kafka topic name
    columnSchema: [ ... ]
  refunds_kafka:
    dataSourceKeyName: mykafka
    tableName: refunds
    columnSchema: [ ... ]
dataSources:
  mykafka:
    dataSourceType: kafka
    keyName: mykafka
```

The **catalog name is `DataSourceDTO.keyName` of the `kafka` datasource** (`mykafka` above). Register
Spark's catalog under exactly that name:

```java
.config("spark.sql.catalog.mykafka",
        "org.yarina.spark.kafka.catalog.KafkaTableCatalog")
```

The catalog name is **never** supplied through `ScheduledTaskDTO.taskProcessorArgs`; it is derived
only from the Kafka `DataSourceDTO`.

Other requirements:

* The bodies inject the already-owned `ConfigRestClientApi` into the catalog with
  `KafkaCatalogConfig.setConfigRestClientApi(...)`. No credentials are logged or persisted in plain
  text; the catalog resolves secrets via `SecretResolver`.
* Each Kafka source `DataSetDTO` must have `tableName` equal to the physical topic name and
  `columnSchema` from which the catalog derives the payload schema. The bodies read the catalog table
  named after the source dataset's **keyName** (`mykafka.orders_kafka` above): the catalog looks up
  metadata via `getDataSetDTO(keyName)` and uses `tableName` only as the Kafka topic. `keyName` and
  `tableName` may therefore differ. Payload columns cannot be named `timestamp`, `offset` or
  `valueSize` — these are read-only broker metadata columns added by the catalog (collisions are
  rejected case-insensitively).
* Topic schemas should be union-compatible when several Kafka sources are declared: columns with the
  same name must have compatible types, missing columns are filled with nulls.
* The target `DataSetDTO` must define a `PRIMARY` (or `UNIQUE`) constraint. The MERGE uses those
  columns as `ON (t.key = q.key ...)`, which makes a replay of the same batch idempotent.

---

## 2. Continuous ingestion

```json
{
  "taskProcessor": "continuousKafkaSparkTaskProcessorBody",
  "dataSetKeyName": "orders_dds",
  "sqlTemplate": { "mergeDML": "sql-template-spark_iceberg.mergeDML.sql" },
  "taskProcessorArgs": {
    "maxIterations": "10",
    "maxOffsetsPerTrigger": "10000",
    "maxBytesPerTrigger": "10485760",
    "triggerInterval": "5 seconds",
    "checkpointLocation": "s3a://checkpoints/orders_dds/kafka"
  }
}
```

| Argument | Required | Meaning |
|----------|----------|---------|
| `maxIterations` | **yes** | Stop the StreamingQuery after this many successfully MERGEd micro-batches. |
| `maxOffsetsPerTrigger` | one of two | Maximum Kafka messages per micro-batch, applied to each topic. Passed to the catalog (native offset limiting). |
| `maxBytesPerTrigger` | one of two | Byte budget per micro-batch, enforced on the union of all topics in `foreachBatch` via the catalog's `valueSize` column. At least one of this and `maxOffsetsPerTrigger` must be set. |
| `checkpointLocation` | **yes** | Stable Spark checkpoint path. Reuse the **same** path on every run; changing it starts a new checkpoint and replays old messages. One query/checkpoint serves all Kafka topics of the target. |
| `triggerInterval` | no | Spark `Trigger.ProcessingTime` string, e.g. `"5 seconds"`. Without it Spark schedules batches as fast as possible. |
| `startingOffsets` | no | Starting offsets for a **new** checkpoint (`earliest`, `latest` or a JSON offset map). After a restart the checkpoint wins. Note that a missing checkpoint always means a fresh start and a potential replay. |
| `watchdogTimeoutMs` | no | Safety timeout for the watchdog (default 600000 ms). A timeout stops the query but does not fail the task when no batch was pending. |

### Architecture and covered use cases

![ContinuousKafkaSparkTaskProcessorBody use cases](continuous-kafka-usecases.png)

Diagram source: [`continuous-kafka-usecases.plantuml`](continuous-kafka-usecases.plantuml).

### Offsets, checkpoints and failure semantics

* Offsets are fixed **only** by Spark's checkpoint, and only after the MERGE into the target has
  returned successfully. The body never calls `KafkaConsumer.commitSync/commitAsync`.
* All Kafka source streams are tagged and unioned into **one** StreamingQuery, so all topic offsets
  are committed by the same checkpoint after a successful MERGE. In `foreachBatch` the batch is split
  back into one global temp view per topic: `global_temp.continuous_batch_<batchId>` for a single
  topic, or `..._<sourceKey>_<n>` suffixes for multiple topics. The views are dropped after each batch.
* A global view is required because `foreachBatch` runs on the streaming query's cloned session while
  `SparkExecuteUtilsImpl` executes the rendered SQL on the driver session.
* The MERGE runs inside `foreachBatch`. If it throws, the exception escapes the callback, Spark does
  not advance the checkpoint, and the batch is replayed. Because the target MERGE is keyed on the
  primary/unique constraint, the replay updates existing rows instead of duplicating them.
* `maxIterations` counts successful MERGEs, not empty batches. The query is stopped by a watchdog
  thread in `run()` — never from `foreachBatch`. A shutdown race between the watchdog and Spark's
  offset fetch is treated as a normal stop once the counter reached the target.
* Empty batches are skipped (no MERGE, no counter increment). `maxBytesPerTrigger` keeps rows in their
  natural order until the byte budget would be exceeded; a single message larger than the budget
  still yields one row.

---

## 3. Time-based ingestion

The scheduler supplies the interval directly on the task DTO; no `taskProcessorArgs` interval keys
are used:

```json
{
  "taskProcessor": "timeBasedKafkaSparkTaskProcessorBody",
  "dataSetKeyName": "orders_dds",
  "intervalStartDateTime": "2026-01-01T00:00:00+00:00",
  "intervalEndDateTime": "2026-01-02T00:00:00+00:00",
  "sqlTemplate": { "mergeDML": "sql-template-spark_iceberg.mergeDML.sql" },
  "taskProcessorArgs": {}
}
```

| Argument / field | Required | Meaning |
|------------------|----------|---------|
| `intervalStartDateTime` | **yes** | ISO-8601 offset datetime, **inclusive**. |
| `intervalEndDateTime` | **yes** | ISO-8601 offset datetime, **exclusive**. Must be after the start. |
| `timestampColumn` | no | Column used for the interval filter; defaults to the catalog's broker `timestamp`. |

* Both interval values are parsed **exclusively** with
  `DateTimeUtils.parseDateTimeFormatWithTZ(...)` and logged with
  `DateTimeUtils.formatDateTimeFormatWithTZ(...)`. No other ISO parser is used. Offsets are honoured
  (for example `2026-01-01T03:00:00+03:00` equals `2026-01-01T00:00:00Z`); invalid or reversed
  intervals fail before any table is read.
* Filtering uses the **Kafka broker timestamp** exposed as the read-only `timestamp` column, not an
  event-time field inside the JSON payload. The filter is half-open: `[start, end)`.
* Every topic is read once as the **broker-side segment** `[intervalStartDateTime, intervalEndDateTime)`:
  the body passes `startingTimestamp`/`endingTimestamp` (formatted with `DateTimeUtils`) to
  `spark.read().table(...)`, and `yarina-spark-kafka-catalog` resolves them with
  `KafkaConsumer.offsetsForTimes`. Only that segment is shipped to Spark; the whole topic is not read.
  A `yarina-spark-kafka-catalog` version with time-index support is required — a missing capability
  fails with `TaskConfigurationException` rather than silently falling back to a full topic read.
* After the broker-side selection the same half-open filter is applied again in Spark as a safeguard
  (millisecond rounding, a wider segment from the catalog, or a catalog regression). The log records
  `intervalStart`, `intervalEnd`, `sourceKey`, `catalogName` and row counts before/after the filter.
* There is no StreamingQuery, no checkpoint and no offset commit. Each topic is registered as
  `global_temp.time_batch_<uuid>` (with a `<sourceKey>_<n>` suffix for multiple topics) and dropped
  after the MERGE.
* Re-running the same interval re-reads the same messages; correctness relies on the idempotent
  target MERGE (`PRIMARY`/`UNIQUE` key). Messages must carry broker timestamps (`offsetsForTimes`).

---

## 4. How the MERGE is built

Both bodies use the same path as other SQL bodies:

1. Resolve the target and all Kafka topic datasets from `SourceConfDTO` as described above.
2. Render the target model script with `JinJavaFactory` using global vars, source config and the
   `ScheduledTaskDTO`. Scripts are split on `SystemVarKeys.SCRIPT_DELIMITER` (`"\n;"`): pre-scripts
   run first, the last command is injected into `{{ script }}` of `getMergeDML()`.
3. Every rendered `ref(...)` / `refCat(...)` occurrence of **each** Kafka source is replaced with that
   topic's global temp view, so the MERGE reads only the current batches instead of the whole topics.
   A model may reference several topics, for example
   `SELECT ... FROM {{ refCat('orders_kafka') }} UNION ALL SELECT ... FROM {{ refCat('refunds_kafka') }}`.
4. `extractMergeOn` expands the target's `PRIMARY`/`UNIQUE` columns into `t.k = q.k AND ...` and
   `SQLTemplateFactory.getMergeDML()` produces the final MERGE (e.g. Iceberg `MERGE INTO ... USING (...)`).

---

## 5. Tests

```bash
# Unit tests: source discovery, catalog name, temp-view wiring, timestamp filter, byte limit
mvn -pl yarina-task-executor-spark-dataset-app -am \
  -Dtest=KafkaSparkProcessorBodyTest -Dsurefire.failIfNoSpecifiedTests=false test

# Guarded integration tests (Docker + Testcontainers Kafka)
mvn -pl yarina-task-executor-spark-dataset-app -am -Dyarina.kafka.it=true \
  -Dtest=KafkaProcessorBodyIT,KafkaSQLProcessorWriteIT -Dsurefire.failIfNoSpecifiedTests=false test
```

The end-to-end test verifies broker-timestamp filtering, multi-topic ingestion and idempotency for
the time-based body, and `maxIterations` + checkpoint-based no-replay for the continuous body.
