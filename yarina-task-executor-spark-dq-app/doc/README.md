# Spark DQ module (`yarina-task-executor-spark-dq-app`)

This module executes Data Quality (DQ) checks as a Spark application. It is not a
long-running service: the task executor submits it to a Spark standalone cluster as a
Spark job, the job evaluates quality metrics for one dataset increment, publishes the
results to Kafka and exits.

The module covers two related configuration layers:

1. **Dataset** configuration in config-svc — columns, physically constructed
   constraints and constraints that exist only for DQ (`constraintLevelCheck: dataQuality`).
2. **Quality metrics** configuration (`kind: QualityMetricsConf`) — test sets,
   the metric, thresholds, expectations and severity.

Typical use: after a dataset has been loaded and compacted, the scenario runs the DQ
task. The task validates the increment and either lets the scenario continue or fails
it when a blocking (`ERROR`) threshold is violated.

---

## 1. Runtime contract

| Item | Value |
|---|---|
| Main class | `org.yarina.taskexecutor.spark.dq.SparkProcessorApplicationDQ` |
| Spring bean / task processor body | `sparkTaskProcessorDQBody` |
| Processor | `sparkStandAloneClusterTaskProcessor` |
| Entry point | [`SparkTaskProcessorDQBody`](../src/main/java/org/yarina/taskexecutor/spark/dq/service/SparkTaskProcessorDQBody.java) |
| Runner | [`QualityMetricRunner`](../src/main/java/org/yarina/taskexecutor/spark/dq/service/QualityMetricRunner.java) |
| Spark version | 3.5.x |
| Java | 17 |

The application is started only as a Spark submission. The processor passes the task
arguments and the config/scheduler REST URLs to the driver; see
[the processor documentation](../../yarina-task-executor-svc/doc/processors.md).
The driver then:

1. validates the incoming `ScheduledTaskDTO`;
2. loads `SourceConfDTO` for the target dataset (the target dataset, its declared
   `sources`, FK reference datasets and datasources);
3. loads **all enabled** `QualityMetricsConf` records for the target dataset from
   config-svc;
4. runs each QM config independently and publishes its status/values to Kafka.

If no enabled QM config exists for the dataset, the job logs a warning and finishes
successfully. This is intentional: DQ is optional for a dataset.

### Metric identifier

Every QM run receives a stable `metricId`:

```text
metricId = first 64 bits of MurmurHash3.hash128(
    targetDataSourceKeyName
  + targetDataSet.databaseSchemaName
  + targetDataSet.tableName
  + qualityMetricsConf.keyName
  + targetDateTime
  + intervalStartDateTime
  + intervalEndDateTime
)
```

The same dataset, QM config and interval always produce the same `metricId`, which is
used as the Kafka key and in the status/value payloads. A different interval or QM key
produces a different id.

---

## 2. Where configuration comes from

The DQ job reads configuration through `ConfigRestClientApi`:

| Purpose | Client call |
|---|---|
| All enabled QM configs for the dataset | `getQualityMetricsConfListByDataSetKeyName(dataSetKeyName)` |
| Datasets and datasources available to templates | `getSourceConfDTO(dataSetKeyName)` |
| SQL scripts referenced by test sets | `getScriptByListOfReference(scriptReferences)` |
| FK reference datasets not present in the source context | `getDataSetDTO(dataSetKeyName)` |

Config-svc exposes the related REST resources:

- `GET /v1_0/configs/quality/metrics` — all QM configs;
- `GET /v1_0/configs/quality/metrics/{keyName}` — one QM config;
- `GET /v1_0/configs/quality/metrics/dataset/{keyName}` — QM configs of a dataset.

In GitOps mode the YAML kind is `QualityMetricsConf`; SQL scripts are separate
`kind: Script` objects referenced by key. See the demo files:

- [`transaction_dds_qm.yaml`](../../demo/conf_git/domains/analytics/quality/metrics/transaction_dds_qm.yaml)
- [`transaction_dds_qm_const.yaml`](../../demo/conf_git/domains/analytics/quality/metrics/transaction_dds_qm_const.yaml)
- [`dq.non_zero_count.sql`](../../demo/conf_git/domains/analytics/sql-scripts/dq/non_zero_count.yaml)
- [`dq.integrity_violations_th.sql`](../../demo/conf_git/domains/analytics/sql-scripts/dq/integrity_violations_th.yaml)

---

## 3. Configuring the dataset

A DQ check is always attached to a `DataSet`. The dataset supplies the table to
validate, the column schema and the constraints. Full dataset syntax is documented in
[datasets.md](../../yarina-config-svc/doc/content_configuration/datasets.md); this
section describes only the parts that matter for DQ.

### 3.1. Target table and schema

```yaml
kind: DataSet
keyName: transaction_dds
dataSourceKeyName: yarinastorage
databaseSchemaName: default
tableName: transaction_dds
scripts:
  - key: dataset-sql-model.transaction_dds.sql
columnSchema:
  - name: id
    description: tx id
    dataType: bigint
    nullable: false
  - name: reg_date_time
    description: Transaction registration
    dataType: timestamp
    nullable: false
  - name: client_id
    description: from client
    dataType: string
    nullable: false
  - name: commission
    description: Commission due to us
    dataType: string
    nullable: false
```

`columnSchema` is not only documentation. The DQ integrity runner uses it to:

- check that every column declared with `nullable: false` contains no nulls;
- compare the declared column set with the actual table columns (schema drift);
- resolve FK column types and build `sourceCastTypes`.

### 3.2. Declared sources

```yaml
sources:
  client_processing:
    properties:
      fetchSize: "10000"
```

`DataSet.sources` makes another dataset available to Jinja templates through
`dataSets['client_processing']` and `refCat('client_processing')`. This is how a DQ
script can join the target table with a reference table.

> `QualityMetricsConf.sources` is stored with the QM config, but the current DQ runtime
> builds its template context from the target dataset's `sources` (plus FK references),
> not from the QM-level `sources` block. Put datasets used by SQL scripts into the
> **dataset's** `sources`.

### 3.3. Constraints and `constraintLevelCheck`

Constraints are declared under `constraints` as a map. The key is the constraint name:

```yaml
constraints:
  transaction_dds_pk:
    type: primary
    columns: id
    enabled: true
    constraintLevelCheck: dataQuality

  transaction_processing_client_fk:
    type: foreign
    columns: client_id
    reference:
      dataSetKeyName: client_processing
      constraintName: client_processing_pk
    enabled: true
    constraintLevelCheck: construct

  transaction_amount_check:
    type: check
    columns: amount
    checkExpr: "amount >= 0"
    enabled: true
    constraintLevelCheck: dataQuality
```

Supported `type` values: `primary`, `foreign`, `unique`, `check`.

`constraintLevelCheck` controls **who enforces or creates the constraint**:

| Value | Physical DDL by the write layer | DQ integrity check |
|---|---|---|
| `construct` | The writer adds/drops the physical constraint using the SQL templates. | Evaluated when `enabled: true`. |
| `dataQuality` | No physical DDL is created. The constraint exists only as metadata for DQ. | Evaluated when `enabled: true`. |
| `none` | No physical DDL is created. | The current runner still evaluates any `enabled: true` constraint; use `enabled: false` to exclude it. |

This is the key use case for `dataQuality`: a table format may not support or enforce a
physical constraint (for example an Iceberg primary key), but the rule must still be
validated. Declare the constraint with `constraintLevelCheck: dataQuality`, keep
`enabled: true`, and the DQ integrity test will check it without asking the writer to
create DDL.

The same distinction is applied by the JDBC writer: only constraints with
`constraintLevelCheck: construct` are added or dropped. DQ integrity itself does not
filter by `constraintLevelCheck`; it inspects every enabled constraint.

> Always set `constraintLevelCheck` explicitly for every constraint. It documents the
> intent and prevents accidental physical DDL when a rule is meant to be DQ-only.

### 3.4. What integrity checks are derived from the dataset

An `integrity` test set reads the dataset metadata and produces one result row per
check:

| Source | Check | Default severity |
|---|---|---|
| `constraints` with `type: primary` | Duplicate primary-key values | `ERROR` |
| `constraints` with `type: unique` | Duplicate unique-key values | `ERROR` |
| `constraints` with `type: check` | Rows violating `checkExpr` | `ERROR` |
| `constraints` with `type: foreign` | Source rows with no matching reference row | `WARN` |
| `columnSchema` with `nullable: false` | Null values in the column | `ERROR` |
| `columnSchema` vs actual table | Missing declared columns (schema drift) | `WARN` |

Only `enabled: true` constraints participate. FK reference datasets are loaded
automatically even if they are not listed in `sources`.

---

## 4. `QualityMetricsConf` reference

One QM config describes one group of checks for one dataset:

```yaml
kind: QualityMetricsConf
dataSetKeyName: transaction_dds
keyName: transaction_dds_qm
description: "Reference DQ config"
enabled: true
save: true
dqThresholdViolationLevel: error

testSets:
  non_zero_count:
    description: count rows of every increment
    type: sparkSQL
    scripts:
      - key: dq.non_zero_count.sql

metric:
  description: count rows of every increment
  type: sparkSQL
  scripts:
    - key: dq.non_zero_count.sql

thresholds:
  non_zero_count_th:
    description: "legacy threshold: any row is a violation"
    type: sparkSQL
    scripts:
      - key: dq.non_zero_count_th.sql
```

| Field | Meaning |
|---|---|
| `dataSetKeyName` | Target dataset. Must exist. |
| `keyName` | Unique QM key. Used in `metricId`, status payload and temp-view name of the metric. |
| `description` | Free text. |
| `enabled` | Only enabled configs are executed. |
| `save` | Publish measured values to Kafka in addition to the metric status. |
| `dqThresholdViolationLevel` | Default severity for thresholds that do not define their own `severity`. |
| `sources` | QM-level source metadata. Stored and returned in the DTO; not used to extend the runtime template context. |
| `testSets` | Map of prepared test sets. Executed first. |
| `metric` | Optional single test set whose result becomes the metric. |
| `thresholds` | Map of checks that evaluate a result and decide whether it is a violation. |

`save: true` does **not** control the metric status. The status (`RUNNING`, `SUCCESS`,
`FAILED`) is always published. `save` controls whether measured values are published
to the value topic.

`metric` is practically required: config-svc resolves a QM config through
`mapQualityMetricsConfDTO`, which currently throws when no `metric` element exists.
Treat `metric` as mandatory.

---

## 5. Test sets

A test set is a named element with a `type` and a list of script references. Supported
types in this module:

| Type | Behaviour |
|---|---|
| `sparkSQL` | Fetches the referenced scripts, renders them as Jinja templates and executes the resulting Spark SQL. |
| `integrity` | Does not use scripts. Runs the metadata-driven integrity checks described above. |

`pushDownSQL` and `objectClass` exist in the shared enum but are not implemented by
this runner; they fail with an unknown-type error.

### 5.1. `sparkSQL` test set

```yaml
testSets:
  client_consistency:
    type: sparkSQL
    scripts:
      - key: dq.client_name_consistency.sql
```

The script must return a table. For expectations, it must contain the configured
`valueColumn` (default `value`). The recommended shape is:

```sql
select 'client_name_mismatch' as subMetricName
     , count(1) as value
from {{ refCat('transaction_dds') }} t
join {{ refCat('client_processing') }} c
  on cast(t.client_id as integer) = c.id
where t.reg_date_time >= timestamp '{{ intervalStartDateTime }}'
  and t.reg_date_time <  timestamp '{{ intervalEndDateTime }}'
  and t.client_name <> c.name
```

- `subMetricName` is optional. It names the measurement in saved values and in
  relative-threshold baselines.
- `value` must be numeric; the runner converts it to `BigDecimal`.
- If `subMetricName` is absent or blank, the engine substitutes the test-set key
  (for the metric — the literal `metric`).

Multiple scripts are concatenated in `order` (scripts without `order` keep their list
position) using the platform script delimiter (`"\n;"`). The combined text must be
valid SQL.

### 5.2. Jinja context

The global context is built from `SourceConfDTO` and `ScheduledTaskDTO`; the SQL runner
additionally injects the QM key and date-only interval bounds.

| Variable | Value |
|---|---|
| `targetDataSetKeyName` | Key of the target dataset. |
| `dataSets` | Map of datasets available in the run. |
| `dataSources` | Map of datasources available in the run. |
| `targetDataSet`, `targetDataSource` | Target objects. |
| `targetDateTime` | Increment target time from the scheduler. |
| `intervalStartDateTime`, `intervalEndDateTime` | Full interval bounds. |
| `intervalStartDate`, `intervalEndDate` | The same bounds as `YYYY-MM-DD`. |
| `qualityMetricsConfKeyName` | Key of the current QM config. |
| `refCat('<dataSetKeyName>')` | Renders `<dataSource>.<schema>.<table>` (or `<dataSource>.<table>` when there is no schema). |
| `refCatSchema('<dataSetKeyName>')` | Renders `<dataSource>.<schema>`. |

Use `refCat(...)` for every table reference. Do not hard-code catalog, schema or table
names; `refCat` keeps the script portable between Spark/Iceberg and JDBC targets.

### 5.3. Temp views and execution order

The runner executes elements in this order:

1. **All `testSets`**. Each result is registered as a temporary view named after its
   map key. This lets later SQL reference the test set by name.
2. **`metric`** (if present). Its result is registered as a temp view named after the
   QM `keyName`, so `{{ qualityMetricsConfKeyName }}` points to the metric.
3. **All `thresholds`**. Threshold results are evaluated but are not registered as
   temp views.

`testSets` is a map; its iteration order is not guaranteed. Use a test-set view from a
threshold (safe, because all test sets run first), not from another test set. If one
test set must feed another, model it as a threshold or split the checks into separate
QM runs.

### 5.4. Example: test set plus legacy threshold

`demo/conf_git/domains/analytics/quality/metrics/transaction_dds_qm.yaml`:

```yaml
testSets:
  non_zero_count:
    description: count rows of every increment more than 0
    type: sparkSQL
    scripts:
      - key: dq.non_zero_count.sql

thresholds:
  non_zero_count_th:
    description: "legacy threshold without expectation: any returned row means a violation"
    type: sparkSQL
    scripts:
      - key: dq.non_zero_count_th.sql
```

`dq.non_zero_count.sql` returns one row with the increment row count:

```sql
select '' subMetricName
     , count(1) value
from {{ refCat(targetDataSetKeyName) }}
where reg_date_time >= timestamp '{{ intervalStartDateTime }}'
  and reg_date_time <  timestamp '{{ intervalEndDateTime }}'
```

`dq.non_zero_count_th.sql` references the test-set view by name:

```sql
select *
from non_zero_count
where value = 0
```

This threshold has no `expectation`, so any returned row — here, an empty increment —
is a violation. This is the backward-compatible legacy mode.

---

## 6. Thresholds and expectations

A threshold is a test set whose result is interpreted as pass/fail.

### 6.1. Without `expectation` (legacy mode)

The runner executes the threshold SQL and calls `count()` on the result. **Any
non-empty result is a violation.** This mode exists for old QM configs; it is useful
when the SQL itself encodes the pass/fail condition.

Severity in legacy mode is taken from the QM `dqThresholdViolationLevel`, unless the
result has a `severity` column (integrity results do). With a `severity` column, any
`ERROR` row wins; otherwise `WARN` is used. A missing QM level is treated as `ERROR`.

### 6.2. With `expectation`

```yaml
thresholds:
  commission_numeric_th:
    type: sparkSQL
    scripts:
      - key: dq.commission_is_numeric.sql
    expectation:
      valueColumn: value
      operator: "="
      threshold: 0
      severity: error
```

The engine:

1. executes the threshold SQL;
2. takes the first row and reads `valueColumn`;
3. converts the value to `BigDecimal`;
4. compares it with the threshold using `operator`;
5. marks the threshold violated when the comparison is false.

Fields:

| Field | Meaning |
|---|---|
| `valueColumn` | Numeric column to compare. Default `value`. Must exist in the result. |
| `operator` | `>`, `>=`, `<`, `<=`, `=`, `!=` (aliases `==`, `<>`). |
| `threshold` | Absolute number or relative object. Required. |
| `severity` | `error`, `warn` or legacy `info`. Overrides `dqThresholdViolationLevel`. |

If the threshold query returns no rows, the measured value is `null` and an expectation
cannot be satisfied — the threshold is violated. Only the first row is used.

Severity resolution: `expectation.severity` → QM `dqThresholdViolationLevel` → `ERROR`.
`INFO` is treated as non-blocking, exactly like `WARN`.

### 6.3. Relative thresholds

A threshold can be relative to a value measured in the same run:

```yaml
thresholds:
  volume_anomaly_th:
    type: sparkSQL
    scripts:
      - key: dq.non_zero_count.sql
    expectation:
      valueColumn: value
      operator: ">="
      threshold:
        relativeTo: non_zero_count
        factor: 0.5
      severity: warn
```

The runner stores baselines while executing test sets and the metric:

| Baseline key | Source |
|---|---|
| `<testSetKey>` | First row of the test set. |
| `<testSetKey>.<subMetricName>` | Each named row of the test set. |
| `<qmKey>` | First row of the metric. |
| `<qmKey>.<subMetricName>` | Each named row of the metric. |

`relativeTo` is looked up in that map, multiplied by `factor`, and then compared with
`operator`. If the baseline is missing, the run fails with a configuration error that
names the QM, threshold and dataset. Relative thresholds only use the current run;
there is no history of previous runs.

### 6.4. Severity and pipeline behaviour

| Severity | Metric status | Pipeline |
|---|---|---|
| `ERROR` | `FAILED` | Stops: `TaskFailedException`. |
| `WARN` | `FAILED` | Continues. |
| `INFO` (legacy) | `FAILED` | Continues, treated as `WARN`. |

If several thresholds fail, one `ERROR` is enough to stop the pipeline. The status
`FAILED` is published before `TaskFailedException` is thrown.

For integrity results, a row-level severity is used: if at least one violating row has
`ERROR`, the threshold is blocking; if all violating rows are `WARN`, the pipeline
continues.

---

## 7. Integrity test sets

An integrity test set is metadata-driven and needs no SQL script:

```yaml
kind: QualityMetricsConf
dataSetKeyName: transaction_dds
keyName: transaction_dds_qm_const
enabled: true
save: true
dqThresholdViolationLevel: error

metric:
  description: "PK, FK, nullable columns and schema drift"
  type: integrity

thresholds:
  integrity_violations_th:
    description: any violation is reported with the severity of the failing check
    type: sparkSQL
    scripts:
      - key: dq.integrity_violations_th.sql
```

`dq.integrity_violations_th.sql` reads the metric temp view by the QM key:

```sql
select *
from {{ qualityMetricsConfKeyName }}
where value > 0
```

The threshold has no `expectation`: every violating row is a failure. The row's
`severity` column decides whether the failure blocks the pipeline.

### 7.1. Result contract

Integrity results are normalised to:

| Column | Meaning |
|---|---|
| `subMetricName` | Constraint name or column name. |
| `value` | Number of violating rows (or missing columns for schema drift). |
| `severity` | `ERROR` or `WARN`. |

Default severities:

| Check | Severity |
|---|---|
| Primary key | `ERROR` |
| Unique key | `ERROR` |
| Check constraint | `ERROR` |
| `nullable: false` column | `ERROR` |
| Foreign key | `WARN` |
| Schema drift | `WARN` |

A foreign key is `WARN` because orphaned rows at the boundary of incremental loads can
be tolerated. To make it blocking, add your own threshold/expectation or a custom
script.

### 7.2. `dataQuality` constraints and physical DDL

`constraintLevelCheck` is a write-layer concern. The integrity runner evaluates every
enabled constraint regardless of whether it is `construct`, `dataQuality` or `none`.
This is what makes the `dataQuality` mode useful:

- the writer does not create physical DDL;
- DQ still validates the rule;
- the table format does not need to enforce the constraint.

If a constraint must be excluded from DQ, set `enabled: false`.

### 7.3. SQL templates and overrides

Integrity checks are rendered from SQL templates under
`sql-scripts/sql-template-<dbtype>/`:

- `primaryKeyCheckIntegrity.sql`
- `foreignKeyCheckIntegrity.sql`
- `uniqueKeyCheckIntegrity.sql`
- `checkConstraintCheckIntegrity.sql`
- `columnNonNullCheckIntegrity.sql`

A template must return a `value` column. `subMetricName` and `severity` are optional;
the runner substitutes the constraint/column name and the default severity. Use
`refCat(...)` rather than hard-coded table names.

For FK checks the runner compares declared column types and exposes
`foreignTypeMismatch` / `foreignTypeMismatchMessage`; the default template casts source
columns to the reference types (`sourceCastTypes`). A type mismatch produces a
diagnostic that names the constraint, dataset and columns instead of a bare Spark
error.

---

## 8. Statuses, Kafka outputs and saving

### 8.1. Metric status

For every QM config the runner publishes `RUNNING` at the start, then `SUCCESS` or
`FAILED`:

| Status | When |
|---|---|
| `RUNNING` | At the start of the QM run. |
| `SUCCESS` | No threshold was violated. |
| `FAILED` | At least one threshold was violated. |
| `ERROR` | Defined in the shared enum, not produced by this runner. |

The status is always published, even when `save: false`.

### 8.2. Kafka configuration

The producer prefix is `yarina.taskexecutor.body.config.dq.kafka.producer`:

| Property | Purpose |
|---|---|
| `...metric.status.topic` | Metric status topic (`metric_status` in the demo). |
| `...metric.value.topic` | Measured values topic (`metric_value` in the demo). |
| `...testSet.status.topic` | Test-set status topic (`metric_test_set_status` in the demo). |
| `...properties.<kafka-producer-property>` | Any Kafka producer property, e.g. `properties.bootstrap.servers`. |

The Kafka key is a `Long` (`metricId` for values/status). Values are JSON.

`MetricDQStatusDTO`:

```json
{
  "metricId": 123,
  "catalogName": "yarinastorage",
  "dataBaseSchemaName": "default",
  "tableName": "transaction_dds",
  "currentDateTime": "...",
  "targetDateTime": "...",
  "intervalStartDateTime": "...",
  "intervalEndDateTime": "...",
  "status": "SUCCESS",
  "metricKeyName": "transaction_dds_qm"
}
```

`MetricDQValueDTO`:

```json
{ "metricId": 123, "subMetricName": "commission_not_numeric", "value": 0 }
```

`MetricDQStatusTestSetDTO` has `id`, `metricId` and `status`. The producer and topic
are configured, but the current `QualityMetricRunner` does not publish per-test-set
statuses; only metric status and metric/threshold values are emitted.

### 8.3. What is saved

| Result | Published when |
|---|---|
| Metric status | Always. |
| Metric `value` rows | `save: true` and `metric` is defined. |
| Threshold measured values | `save: true`, the threshold has `expectation`, and a value was read. |

For a metric, a blank/missing `subMetricName` becomes `metric`. For a threshold, the
threshold key becomes the `subMetricName`.

---

## 9. Demo wiring

The demo uses the DQ app as the `quality` task of the `spark-dq` scenario:

[`spark-dq.yaml`](../../demo/conf_git/domains/platform/scenarios/spark-dq.yaml):

```text
check → begin → prepare → load → compact → finally
                         └────→ quality ────┘
```

`load` and `quality` both feed `finally`; `quality` runs after `load`. The schedule
[`regular.yaml`](../../demo/conf_git/domains/analytics/schedules/regular.yaml) runs
`transaction_dds` with `spark-dq` and passes a daily interval.

Task template
[`sparkDQTemplate.yaml`](../../demo/conf_git/domains/platform/tasks/sparkDQTemplate.yaml):

```yaml
kind: Task
name: sparkDQTemplate
template: sparkTemplate
taskProcessorBody: sparkTaskProcessorDQBody
taskProcessorArgs:
  deploy.appResource: file:///opt/yarina-task-spark-apps/yarina-task-executor-spark-dq-app-1.2.0-jar-with-dependencies.jar
  deploy.mainClass: org.yarina.taskexecutor.spark.dq.SparkProcessorApplicationDQ
  yarina.taskexecutor.body.config.dq.kafka.producer.metric.status.topic: metric_status
  yarina.taskexecutor.body.config.dq.kafka.producer.metric.value.topic: metric_value
  yarina.taskexecutor.body.config.dq.kafka.producer.testSet.status.topic: metric_test_set_status
  yarina.taskexecutor.body.config.dq.kafka.producer.properties.bootstrap.servers: "broker:9092"
```

`sparkTemplate` supplies the processor (`sparkStandAloneClusterTaskProcessor`), the
cluster URL and the Spark properties.

### Demo QM configs

| Config | Purpose |
|---|---|
| `transaction_dds_qm` | Legacy threshold, validity checks, denormalisation consistency, relative volume anomaly. |
| `transaction_dds_qm_hybrid` | Same checks using only expectations (absolute and relative). |
| `transaction_dds_qm_const` | Integrity: PK, FK, nullable columns, schema drift. |
| `client_processing_qm_const` | Integrity: PK, UK, nullable columns, schema drift on the reference dataset. |
| `aggregation_pay_per_client_daily_mart_qm` | Reconciliation of mart aggregates against facts. |
| `aggregation_pay_per_client_daily_mart_qm_const` | Integrity for the mart. |

### Demo `transaction_dds_qm` checks

| Threshold | Script | Rule | Severity |
|---|---|---|---|
| `non_zero_count_th` | `dq.non_zero_count_th.sql` | Legacy: zero rows is a violation. | QM level (`error`) |
| `volume_anomaly_th` | `dq.non_zero_count.sql` | `value >= non_zero_count * 0.5` | `warn` |
| `commission_numeric_th` | `dq.commission_is_numeric.sql` | Non-numeric commissions `= 0` | `error` |
| `provider_id_format_th` | `dq.provider_id_format.sql` | Invalid provider ids `= 0` | `error` |
| `reg_date_time_range_th` | `dq.reg_date_time_range.sql` | Out-of-range timestamps `= 0` | `error` |
| `client_name_consistency_th` | `dq.client_name_consistency.sql` | Denormalisation mismatches `= 0` | `warn` |

The first threshold is the backward-compatibility example. The rest demonstrate
absolute expectations and a relative expectation.

---

## 10. Diagnostics

- SQL fetch/render/execute errors are wrapped with the QM key, test-set key and dataset:
  `QM transaction_dds_qm, testSet commission_numeric_th, dataset transaction_dds: ...`.
- Integrity errors name the constraint, its type, the dataset and the columns:
  `Constraint transaction_processing_client_fk (foreign), dataset transaction_dds, column(s) client_id: ...`.
- FK type mismatches add an explicit prefix with source and reference types.
- The rendered SQL is logged at `DEBUG`; production logs stay readable.
- A missing `valueColumn`, an unsupported operator, a missing absolute threshold or an
  unavailable relative baseline is a `TaskConfigurationException` with context, not an
  opaque Spark failure.
- The metric status is published as `RUNNING` before test sets execute. If an exception
  occurs before threshold evaluation (bad SQL, missing script, bad template), no
  `FAILED` status is published for that run; the last status remains `RUNNING`. Check
  the task logs for the diagnostic.

---

## 11. Limitations

- `QualityMetricsConf.sources` is not merged into the runtime template context. Use the
  dataset's `sources` to expose additional tables to scripts.
- Per-test-set statuses are not published, although the Kafka template/topic exist.
- Relative thresholds only use values measured in the current run.
- `testSets` iteration order is not guaranteed; avoid referencing one test set from
  another.
- An expectation uses only the first row of the result. Design the SQL to return exactly
  one numeric value.
- `pushDownSQL` and `objectClass` test-set types are not implemented here.
- The DQ job never creates physical constraints; `constraintLevelCheck` only controls
  the write layer, while DQ validates enabled constraints.
- Historical trending is not stored by this module; it only publishes to Kafka.

---

## 12. Checklist for a new DQ check

1. Add the dataset `columnSchema` and constraints; mark DQ-only constraints with
   `constraintLevelCheck: dataQuality`.
2. Expose any joined dataset through the target dataset's `sources`.
3. Create a `kind: Script` SQL returning `subMetricName` and `value`.
4. Add a `QualityMetricsConf` with a `metric` (required by config-svc) and, optionally,
   prepared `testSets`.
5. Add thresholds. Use `expectation` for value-based checks and omit it only for legacy
   row-based checks.
6. Choose severity deliberately: `ERROR` blocks the pipeline, `WARN` only marks the
   metric `FAILED`.
7. Set `save: true` if measured values are needed for history/trends.
8. Add the task to the scenario and verify the Kafka topics are configured.

## See also

- [Processor documentation](../../yarina-task-executor-svc/doc/processors.md)
- [Dataset configuration](../../yarina-config-svc/doc/content_configuration/datasets.md)
- [Legacy DQ guide (RU)](../../doc-ru/dq/README.md)
- [Demo `transaction_dds_qm`](../../demo/conf_git/domains/analytics/quality/metrics/transaction_dds_qm.yaml)
- [Demo `transaction_dds` dataset](../../demo/conf_git/domains/analytics/domains/analytics/datasets/transaction_dds/transaction_dds.yaml)
