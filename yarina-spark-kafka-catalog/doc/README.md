# yarina-spark-kafka-catalog

Spark DataSource V2 catalog that exposes Kafka topics as regular Spark tables. Table metadata is
loaded from Yarina `DataSetDTO` / `DataSourceDTO`, so schema and connection settings are managed
in the same metadata store as the rest of the platform.

Typical usage:

```java
spark.readStream().table("mykafka.orders");
spark.read().table("mykafka.orders");
rows.writeTo("mykafka.orders_copy").option("key.column", "uid").append();
spark.sql("INSERT INTO mykafka.orders_copy SELECT uid, amount FROM mykafka.orders");
```

The catalog is **read/write only**: `loadTable` is supported, while `listTables`, `CREATE TABLE`,
`ALTER TABLE`, `DROP TABLE` and `RENAME TABLE` are intentionally unsupported.

---

## 1. Prerequisites

| Requirement | Notes |
|-------------|-------|
| Spark 3.5.x, Scala 2.12 | Compiled against `spark-sql_2.12:3.5.8`. |
| Java 17 | Same target as the parent project. |
| Kafka broker | The catalog talks to the broker with `kafka-clients:3.7.1`. |
| Yarina metadata API | An implementation of `ConfigRestClientApi` must be available in the driver JVM. |
| `spark-sql-kafka-0-10_2.12:3.5.8` | Pinned as a `provided` dependency for classpath compatibility. Reads and writes use the Kafka client API directly, not Spark's internal `KafkaSourceProvider`. |

---

## 2. Installation and registration

Add the module to a Spark application:

```xml
<dependency>
    <groupId>yarina</groupId>
    <artifactId>yarina-spark-kafka-catalog</artifactId>
    <version>${yarina.version}</version>
</dependency>
```

Register the catalog in the Spark session:

```java
SparkSession spark = SparkSession.builder()
        .appName("Kafka catalog example")
        .config("spark.sql.catalog.mykafka",
                "org.yarina.spark.kafka.catalog.KafkaTableCatalog")
        .config("spark.sql.catalog.mykafka.bootstrap.servers", "broker-1:9092,broker-2:9092")
        .config("spark.sql.catalog.mykafka.table.cache.ttl.ms", "300000")
        .config("spark.sql.catalog.mykafka.configRestClientApi",
                "com.acme.yarina.ConfigRestClientApiImpl")
        .getOrCreate();
```

If the Spark application already owns a configured `ConfigRestClientApi` bean, inject it instead of
using reflection:

```java
KafkaCatalogConfig.setConfigRestClientApi(configRestClientApi);
```

An injected client takes precedence over the `configRestClientApi` option. Use
`KafkaCatalogConfig.clearConfigRestClientApi()` only in tests.

### Yarina metadata mapping

For a table `mykafka.orders`:

1. `ConfigRestClientApi.getDataSetDTO("orders")` must return a `DataSetDTO`. The table name is the
   dataset's **`keyName`**, not its `tableName`.
   - `keyName` is the metadata key and the catalog table name. It may differ from `tableName` when a
     Kafka source dataset and another dataset share a physical table name.
   - `tableName` (when set) is the **physical Kafka topic** consumed by this table; if it is empty,
     the catalog falls back to the table name.
   - `columnSchema` defines the Spark schema; set `ColumnDTO.order` to guarantee column order.
   - `dataSourceKeyName` points to a `DataSourceDTO` with `dataSourceType = kafka`. Other types are
     rejected with `IllegalArgumentException`.
   - `properties` may contain additional options such as `key.column` or Kafka client settings.
2. `ConfigRestClientApi.getDataSourceDTO(dataSourceKeyName)` must return a `DataSourceDTO`.
   - `databaseProtocol` should be `kafka` when present.
   - `service.host` / `service.port` or `service.properties["bootstrap.servers"]` define brokers.
   - `service.properties` may contain any Kafka consumer/producer option.
   - Keys prefixed with `kafka.` are normalized by removing the prefix.

Loaded tables are cached for `table.cache.ttl.ms` (default 300000 ms / 5 minutes). Call
`KafkaTableCatalog.clearCache()` to force a metadata reload. Schema resolution has an additional
cache keyed by `DataSetDTO.keyName`: after an in-place schema change call
`KafkaSchemaResolver.invalidate(dataSetKey)` (or restart the JVM).

---

## 3. Reading

```java
// Streaming: earliest is the default starting offset.
Dataset<Row> orders = spark.readStream()
        .option("startingOffsets", "earliest")
        .option("maxOffsetsPerTrigger", "10000")
        .table("mykafka.orders");

// Batch: earliest..latest by default.
Dataset<Row> snapshot = spark.read()
        .option("startingOffsets", "earliest")
        .option("endingOffsets", "latest")
        .table("mykafka.orders");
```

Offset options accept `earliest`, `latest`, or a JSON map such as
`{"orders":{"0":120,"1":75}}` (end offsets are exclusive). `maxOffsetsPerTrigger` applies to
micro-batch reads only; when set, partitions are processed in ascending order and the limit is
distributed across them.

### Broker time index (batch only)

For large topics the broker can select the segment before data is sent to Spark:

```java
Dataset<Row> snapshot = spark.read()
    .option("startingTimestamp", "2026-01-01T00:00:00+00:00")
    .option("endingTimestamp", "2026-01-02T00:00:00+00:00")
    .table("mykafka.orders");
```

| Option | Format | Semantics |
|--------|--------|-----------|
| `startingTimestamp` | ISO-8601 **with offset** (e.g. `2026-01-01T00:00:00+00:00`) or epoch milliseconds | Inclusive lower broker-time bound. Per partition: first offset with `timestamp >= start`. |
| `endingTimestamp` | ISO-8601 with offset or epoch milliseconds | Exclusive upper broker-time bound. Per partition: first offset with `timestamp >= end`; that offset is **not** read. |

* `[start, end)` is resolved per partition on the driver with `KafkaConsumer.offsetsForTimes`. With
  only `startingTimestamp` the end is the current log end; with only `endingTimestamp` the start is
  the log beginning. With neither option the usual `startingOffsets`/`endingOffsets` rules apply.
* A timestamp bound combined with a **different** explicit offset bound is rejected with
  `IllegalArgumentException` (for example `startingTimestamp` + `startingOffsets=42`). The implicit
  defaults `startingOffsets=earliest` / `endingOffsets=latest` are compatible.
* `startingTimestamp == endingTimestamp` produces an empty segment (zero rows); a start after the end
  is an error. A `startingTimestamp` in the future yields zero rows; an `endingTimestamp` beyond the
  log end simply includes everything up to the log end.
* Partitions where the start has no matching offset are skipped. A `null` upper-bound result falls back
  to the current log end. Missing timestamps still produce a warning: `offsetsForTimes` needs a
  timestamp in each message. With Kafka's usual `CreateTime` the producer sets one automatically, but
  a producer that explicitly sends no timestamp makes time-indexing impossible.
* These options are **batch-only**: `spark.readStream().table(...)` with either of them throws
  `UnsupportedOperationException`. Applying the same time window to every micro-batch would silently
  lose data. Use checkpointed offsets for streaming reads instead.

Each Kafka message value must be a JSON object whose fields match the dataset schema. The message
key is ignored on read. Schema inference supports common scalar types, `decimal(p,s)`, arrays,
structs and `map<string,string>`; see “Value format caveats” below.

### Synthetic broker columns

Every table schema appends three **read-only** metadata columns after the payload fields:

| Column | Spark type | Value |
|--------|------------|-------|
| `timestamp` | `TimestampType` | `ConsumerRecord.timestamp()` (broker milliseconds converted to Spark microseconds); `null` when the broker timestamp is negative/absent. |
| `offset` | `LongType` | `ConsumerRecord.offset()`. |
| `valueSize` | `LongType` | Byte length of `ConsumerRecord.value()`, `0` for a null value. |

These fields are marked with the field metadata key `yarina.kafka.synthetic` and are never parsed
from the JSON value. They are excluded from JSON writes: the write path drops them from the message
value, so `INSERT INTO ... SELECT * FROM mykafka.orders` does **not** persist `timestamp`, `offset`
or `valueSize` into the new record. `SELECT *` is therefore safe for time-based filtering (for
example `WHERE timestamp > ...`) and for copying rows between topics. The table declares
`ACCEPT_ANY_SCHEMA`, so writes may also supply only a subset of columns. A payload dataset cannot
use these names (collisions are rejected case-insensitively), and `key.column` cannot point at them.

---

## 4. Writing

```java
rows.writeTo("mykafka.orders_copy")
        .option("key.column", "uid")
        .option("value.format", "json")
        .append();

spark.sql("INSERT INTO mykafka.orders_copy SELECT uid, amount FROM mykafka.orders");
```

Streaming writes are exposed through Spark's V2 streaming write API (`writeStream.toTable(...)`).
Write options:

| Option | Default | Description |
|--------|---------|-------------|
| `key.column` | none | Column used as the Kafka message key (UTF-8 string bytes). Without it the key is `null`. For `INSERT INTO`, set it in the target dataset properties because SQL has no DataFrame option. |
| `value.format` | `json` | Only `json` is implemented. |
| `topic` | table name | Overrides the target topic for this write. |
| `acks`, `enable.idempotence`, `retries`, etc. | `all`, `true`, `3` | Standard Kafka producer options. |

The payload columns of the row are serialized as a JSON object in the message value. Synthetic
broker columns (`timestamp`, `offset`, `valueSize`) are ignored on write, even with `SELECT *`.
Non-nullable payload columns must not be null; nullable nulls are written as JSON `null`.

---

## 5. Secrets

Never put a plain-text password in `sasl.jaas.config`, catalog options, or metadata. Configure a
Yarina `SecretProvider` instead:

```properties
spark.sql.catalog.mykafka.security.protocol=SASL_SSL
spark.sql.catalog.mykafka.sasl.mechanism=PLAIN
spark.sql.catalog.mykafka.sasl.username=alice
spark.sql.catalog.mykafka.secretProvider=com.acme.security.BaoJdbcSecretProvider
spark.sql.catalog.mykafka.secret-key=secret/data/kafka:password
# Optional provider coordinates:
spark.sql.catalog.mykafka.vault-url=https://vault.example.com:8200
spark.sql.catalog.mykafka.vault-role=kafka-reader
```

`KafkaOptionsResolver` replaces any supplied JAAS config with
`... password="${yarina.sasl.password}";` while building the table options. The placeholder is
resolved to the real value only in `KafkaConsumerFactory` / `KafkaProducerFactory`, immediately
before creating a client. Provider keys are removed, and the options map is masked for logging via
`KafkaOptionsResolver.sanitized(...)`. If the placeholder is present but no provider is configured,
client creation fails with a `SecurityException`.

---

## 6. Delivery guarantees

* Producers use `acks=all`, `enable.idempotence=true` and retries by default.
* A write commits only after `producer.flush()` and all send futures are acknowledged successfully.
* Kafka cannot roll back records: `abort()` only logs, so a Spark task retry can produce duplicates.
  Delivery is **at-least-once**, not exactly-once via Kafka transactions.
* If idempotent producers are unavailable (old broker, unsupported configuration), the factory logs
  a warning and falls back to `acks=all` without idempotence. Deduplication is then the consumer's
  responsibility.
* Producers are cached per datasource and broker list; secrets are not part of the cache key.

---

## 7. Value format caveats

* **Avro is not supported** in this version. Only JSON values are read and written.
* `json`, `struct` and `object` dataset types are exposed as Spark `StringType`: the raw JSON text is
  preserved instead of being parsed into a nested row.
* `map<k,v>` is exposed as `MapType(StringType, StringType)` regardless of the declared key/value
  types. Nested maps are not supported by the JSON serializer.
* Timestamps are serialized as ISO-8601 UTC strings and read from ISO-8601 text or epoch
  milliseconds/microseconds. Date values use `YYYY-MM-DD`; binary values use Base64.
* `startingOffsets` / `endingOffsets` are consumed by batch reads and `startingOffsets` by
  streaming reads; checkpointed streaming offsets override the configured value after restart.
* `startingTimestamp` / `endingTimestamp` are batch-only; streaming reads reject them with
  `UnsupportedOperationException`. They require broker-side message timestamps (`offsetsForTimes`).

---

## 8. Tests

```bash
# Unit tests (no Docker required)
mvn -pl yarina-spark-kafka-catalog test

# Integration tests with Testcontainers Kafka and a local Spark session
mvn -pl yarina-spark-kafka-catalog \
  -Dyarina.kafka.it=true -Dtest=KafkaCatalogIT test
```

The integration test covers streaming reads with schema inference, batch writes with a message key,
and `INSERT INTO` from one Kafka topic to another.
