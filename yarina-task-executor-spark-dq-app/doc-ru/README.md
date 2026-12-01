# Spark DQ-модуль (`yarina-task-executor-spark-dq-app`)

Модуль выполняет проверки качества данных (Data Quality, DQ) как Spark-приложение.
Это не постоянно работающий сервис: executor задач отправляет приложение в
standalone-кластер Spark как spark-job, job проверяет один инкремент датасета,
публикует результаты в Kafka и завершается.

Модуль охватывает два уровня конфигурации:

1. **Датасет** в config-svc — колонки, физически создаваемые ограничения и
   ограничения, которые существуют только для DQ (`constraintLevelCheck: dataQuality`).
2. **Конфигурация метрик качества** (`kind: QualityMetricsConf`) — тестовые наборы,
   метрика, пороги, ожидания (`expectation`) и severity.

Типовой сценарий: после загрузки и компакции датасета сценарий запускает DQ-задачу.
Она проверяет инкремент и либо пропускает сценарий дальше, либо останавливает его,
если нарушен блокирующий (`ERROR`) порог.

---

## 1. Контракт запуска

| Элемент | Значение |
|---|---|
| Главный класс | `org.yarina.taskexecutor.spark.dq.SparkProcessorApplicationDQ` |
| Spring-бин / тело задачи | `sparkTaskProcessorDQBody` |
| Процессор | `sparkStandAloneClusterTaskProcessor` |
| Точка входа | [`SparkTaskProcessorDQBody`](../src/main/java/org/yarina/taskexecutor/spark/dq/service/SparkTaskProcessorDQBody.java) |
| Исполнитель проверок | [`QualityMetricRunner`](../src/main/java/org/yarina/taskexecutor/spark/dq/service/QualityMetricRunner.java) |
| Версия Spark | 3.5.x |
| Java | 17 |

Приложение запускается только как Spark-подстановка. Процессор передаёт драйверу
аргументы задачи и REST-адреса config/scheduler; см.
[документацию процессора](../../yarina-task-executor-svc/doc-ru/processors.md).
Драйвер:

1. валидирует входящий `ScheduledTaskDTO`;
2. загружает `SourceConfDTO` для целевого датасета (целевой датасет, его `sources`,
   датасеты FK-ссылок и datasource'ы);
3. загружает **все включённые** `QualityMetricsConf` целевого датасета из config-svc;
4. независимо выполняет каждый QM-конфиг и публикует его статус/значения в Kafka.

Если для датасета нет ни одного включённого QM-конфига, job пишет предупреждение и
успешно завершается. Это сделано намеренно: DQ не обязателен для каждого датасета.

### Идентификатор метрики

Для каждого прогона QM вычисляется стабильный `metricId`:

```text
metricId = первые 64 бита MurmurHash3.hash128(
    targetDataSourceKeyName
  + targetDataSet.databaseSchemaName
  + targetDataSet.tableName
  + qualityMetricsConf.keyName
  + targetDateTime
  + intervalStartDateTime
  + intervalEndDateTime
)
```

Один и тот же датасет, QM-конфиг и интервал всегда дают один и тот же `metricId`.
Он используется как ключ Kafka и в payload статуса/значений. Другой интервал или
другой ключ QM дают другой id.

---

## 2. Откуда берётся конфигурация

DQ-job читает конфигурацию через `ConfigRestClientApi`:

| Назначение | Вызов клиента |
|---|---|
| Все включённые QM-конфиги датасета | `getQualityMetricsConfListByDataSetKeyName(dataSetKeyName)` |
| Датасеты и datasource'ы для шаблонов | `getSourceConfDTO(dataSetKeyName)` |
| SQL-скрипты тестовых наборов | `getScriptByListOfReference(scriptReferences)` |
| Датасеты FK-ссылок, которых нет в контексте | `getDataSetDTO(dataSetKeyName)` |

config-svc предоставляет REST-ресурсы:

- `GET /v1_0/configs/quality/metrics` — все QM-конфиги;
- `GET /v1_0/configs/quality/metrics/{keyName}` — один QM-конфиг;
- `GET /v1_0/configs/quality/metrics/dataset/{keyName}` — QM-конфиги датасета.

В GitOps-режиме YAML-тип — `QualityMetricsConf`; SQL-скрипты — отдельные объекты
`kind: Script`, на которые ссылаются по ключу. Примеры в demo:

- [`transaction_dds_qm.yaml`](../../demo/conf_git/domains/analytics/quality/metrics/transaction_dds_qm.yaml)
- [`transaction_dds_qm_const.yaml`](../../demo/conf_git/domains/analytics/quality/metrics/transaction_dds_qm_const.yaml)
- [`dq.non_zero_count.sql`](../../demo/conf_git/domains/analytics/sql-scripts/dq/non_zero_count.yaml)
- [`dq.integrity_violations_th.sql`](../../demo/conf_git/domains/analytics/sql-scripts/dq/integrity_violations_th.yaml)

---

## 3. Конфигурирование датасета

DQ-проверка всегда привязана к `DataSet`. Датасет задаёт проверяемую таблицу, схему
колонок и ограничения. Полный синтаксис датасета описан в
[datasets.md](../../yarina-config-svc/doc-ru/content_configuration/datasets.md); здесь
только то, что важно для DQ.

### 3.1. Целевая таблица и схема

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

`columnSchema` — не просто документация. Integrity-исполнитель DQ использует её,
чтобы:

- проверять отсутствие null в каждой колонке с `nullable: false`;
- сравнивать объявленный набор колонок с фактическими колонками таблицы (schema drift);
- определять типы колонок FK и строить `sourceCastTypes`.

### 3.2. Объявленные источники

```yaml
sources:
  client_processing:
    properties:
      fetchSize: "10000"
```

`DataSet.sources` делает другой датасет доступным Jinja-шаблонам через
`dataSets['client_processing']` и `refCat('client_processing')`. Именно так DQ-скрипт
может джойнить целевую таблицу со справочником.

> `QualityMetricsConf.sources` сохраняется вместе с QM-конфигом, но текущий DQ-runtime
> строит контекст шаблонов из `sources` целевого датасета (плюс FK-ссылки), а не из
> блока `sources` на уровне QM. Датасеты, которые нужны SQL-скриптам, добавляйте в
> **`sources` датасета**.

### 3.3. Ограничения и `constraintLevelCheck`

Ограничения объявляются в `constraints` как карта. Ключ — имя ограничения:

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

Поддерживаемые `type`: `primary`, `foreign`, `unique`, `check`.

`constraintLevelCheck` определяет, **кто создаёт или обеспечивает ограничение**:

| Значение | Физический DDL слоя записи | Integrity-проверка DQ |
|---|---|---|
| `construct` | Слой записи добавляет/удаляет физическое ограничение по SQL-шаблонам. | Выполняется при `enabled: true`. |
| `dataQuality` | Физический DDL не создаётся. Ограничение существует только как метаданные для DQ. | Выполняется при `enabled: true`. |
| `none` | Физический DDL не создаётся. | Текущий исполнитель всё равно проверяет любое ограничение с `enabled: true`; чтобы исключить его из DQ, задайте `enabled: false`. |

В этом и состоит основной смысл `dataQuality`: формат таблицы может не поддерживать
или не обеспечивать физическое ограничение (например, primary key в Iceberg), но
правило всё равно нужно проверять. Объявите ограничение с
`constraintLevelCheck: dataQuality`, оставьте `enabled: true` — и DQ integrity
проверит его, не требуя от слоя записи создавать DDL.

То же разделение использует JDBC-writer: только ограничения с
`constraintLevelCheck: construct` добавляются и удаляются. Сам DQ integrity не
фильтрует по `constraintLevelCheck`; он смотрит на все включённые ограничения.

> Всегда задавайте `constraintLevelCheck` явно. Это документирует намерение и
> защищает от случайного физического DDL, когда правило задумано только для DQ.

### 3.4. Какие integrity-проверки выводятся из датасета

Тестовый набор `integrity` читает метаданные датасета и формирует по строке на
проверку:

| Источник | Проверка | Severity по умолчанию |
|---|---|---|
| `constraints` с `type: primary` | Дубликаты значений первичного ключа | `ERROR` |
| `constraints` с `type: unique` | Дубликаты значений уникального ключа | `ERROR` |
| `constraints` с `type: check` | Строки, нарушающие `checkExpr` | `ERROR` |
| `constraints` с `type: foreign` | Строки источника без пары в справочнике | `WARN` |
| `columnSchema` с `nullable: false` | Null-значения в колонке | `ERROR` |
| `columnSchema` против фактической таблицы | Отсутствующие объявленные колонки (schema drift) | `WARN` |

Участвуют только ограничения с `enabled: true`. Датасеты FK-ссылок загружаются
автоматически, даже если их нет в `sources`.

---

## 4. Справочник `QualityMetricsConf`

Один QM-конфиг описывает одну группу проверок одного датасета:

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

| Поле | Значение |
|---|---|
| `dataSetKeyName` | Целевой датасет. Должен существовать. |
| `keyName` | Уникальный ключ QM. Используется в `metricId`, payload статуса и имени temp-view метрики. |
| `description` | Произвольный текст. |
| `enabled` | Выполняются только включённые конфиги. |
| `save` | Публиковать измеренные значения в Kafka дополнительно к статусу метрики. |
| `dqThresholdViolationLevel` | Severity по умолчанию для порогов без собственного `severity`. |
| `sources` | Метаданные источников на уровне QM. Сохраняются и возвращаются в DTO, но не расширяют runtime-контекст шаблонов. |
| `testSets` | Карта подготовительных тестовых наборов. Выполняются первыми. |
| `metric` | Необязательный одиночный тестовый набор, результат которого становится метрикой. |
| `thresholds` | Карта проверок, которые решают, является ли результат нарушением. |

`save: true` **не** управляет статусом метрики. Статус (`RUNNING`, `SUCCESS`,
`FAILED`) публикуется всегда. `save` управляет публикацией измеренных значений в
топик значений.

`metric` фактически обязателен: config-svc собирает QM-конфиг через
`mapQualityMetricsConfDTO`, который сейчас падает, если элемента `metric` нет.
Считайте `metric` обязательным.

---

## 5. Тестовые наборы

Тестовый набор — именованный элемент с `type` и списком ссылок на скрипты.
Поддерживаемые в этом модуле типы:

| Тип | Поведение |
|---|---|
| `sparkSQL` | Загружает указанные скрипты, рендерит их как Jinja-шаблоны и выполняет полученный Spark SQL. |
| `integrity` | Не использует скрипты. Выполняет metadata-driven integrity-проверки, описанные выше. |

`pushDownSQL` и `objectClass` есть в общем enum, но не реализованы этим
исполнителем; они завершаются ошибкой неизвестного типа.

### 5.1. Тестовый набор `sparkSQL`

```yaml
testSets:
  client_consistency:
    type: sparkSQL
    scripts:
      - key: dq.client_name_consistency.sql
```

Скрипт должен вернуть таблицу. Для `expectation` в ней должна быть колонка,
указанная в `valueColumn` (по умолчанию `value`). Рекомендуемая форма:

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

- `subMetricName` необязателен. Он задаёт имя измерения в сохранённых значениях и в
  baseline относительных порогов.
- `value` должно быть числом; исполнитель приводит его к `BigDecimal`.
- Если `subMetricName` нет или он пуст, движок подставляет ключ тестового набора
  (для метрики — литерал `metric`).

Несколько скриптов объединяются в порядке `order` (скрипты без `order` сохраняют
позицию в списке) разделителем платформы (`"\n;"`). Итоговый текст должен быть
корректным SQL.

### 5.2. Контекст Jinja

Глобальный контекст строится из `SourceConfDTO` и `ScheduledTaskDTO`; SQL-исполнитель
дополнительно добавляет ключ QM и границы интервала в формате даты.

| Переменная | Значение |
|---|---|
| `targetDataSetKeyName` | Ключ целевого датасета. |
| `dataSets` | Карта датасетов, доступных в прогоне. |
| `dataSources` | Карта datasource'ов, доступных в прогоне. |
| `targetDataSet`, `targetDataSource` | Целевые объекты. |
| `targetDateTime` | Целевое время инкремента из планировщика. |
| `intervalStartDateTime`, `intervalEndDateTime` | Полные границы интервала. |
| `intervalStartDate`, `intervalEndDate` | Те же границы в формате `YYYY-MM-DD`. |
| `qualityMetricsConfKeyName` | Ключ текущего QM-конфига. |
| `refCat('<dataSetKeyName>')` | Рендерит `<dataSource>.<schema>.<table>` (или `<dataSource>.<table>` без схемы). |
| `refCatSchema('<dataSetKeyName>')` | Рендерит `<dataSource>.<schema>`. |

Используйте `refCat(...)` для всех ссылок на таблицы. Не хардкодьте catalog, схему
или имя таблицы; `refCat` сохраняет переносимость скрипта между Spark/Iceberg и JDBC.

### 5.3. Temp-view и порядок выполнения

Исполнитель выполняет элементы в таком порядке:

1. **Все `testSets`**. Каждый результат регистрируется как временное представление
   с именем ключа карты. Это позволяет последующему SQL ссылаться на тестовый набор
   по имени.
2. **`metric`** (если задан). Его результат регистрируется как temp-view с именем
   `keyName` QM, поэтому `{{ qualityMetricsConfKeyName }}` указывает на метрику.
3. **Все `thresholds`**. Результаты порогов вычисляются, но не регистрируются как
   temp-view.

`testSets` — карта; порядок её обхода не гарантирован. Ссылайтесь на view
тестового набора из порога (это безопасно, все testSets уже выполнены), а не из
другого тестового набора. Если один тестовый набор должен питать другой,
смоделируйте это как порог или разделите проверки на разные QM-прогоны.

### 5.4. Пример: тестовый набор и legacy-порог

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

`dq.non_zero_count.sql` возвращает одну строку с количеством строк инкремента:

```sql
select '' subMetricName
     , count(1) value
from {{ refCat(targetDataSetKeyName) }}
where reg_date_time >= timestamp '{{ intervalStartDateTime }}'
  and reg_date_time <  timestamp '{{ intervalEndDateTime }}'
```

`dq.non_zero_count_th.sql` ссылается на view тестового набора по имени:

```sql
select *
from non_zero_count
where value = 0
```

У этого порога нет `expectation`, поэтому любая возвращённая строка — здесь пустой
инкремент — является нарушением. Это обратно совместимый legacy-режим.

---

## 6. Пороги и ожидания

Порог — это тестовый набор, результат которого интерпретируется как pass/fail.

### 6.1. Без `expectation` (legacy-режим)

Исполнитель выполняет SQL порога и вызывает `count()` для результата. **Любой
непустой результат — нарушение.** Этот режим нужен для старых QM-конфигов; он удобен,
когда сам SQL кодирует условие pass/fail.

Severity в legacy-режиме берётся из `dqThresholdViolationLevel` QM, если в
результате нет колонки `severity` (в integrity-результатах она есть). При наличии
`severity` побеждает любая строка `ERROR`; иначе используется `WARN`. Если уровень QM
не задан, он трактуется как `ERROR`.

### 6.2. С `expectation`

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

Движок:

1. выполняет SQL порога;
2. берёт первую строку и читает `valueColumn`;
3. приводит значение к `BigDecimal`;
4. сравнивает его с порогом через `operator`;
5. считает порог нарушенным, если сравнение ложно.

Поля:

| Поле | Значение |
|---|---|
| `valueColumn` | Числовая колонка для сравнения. По умолчанию `value`. Должна быть в результате. |
| `operator` | `>`, `>=`, `<`, `<=`, `=`, `!=` (алиасы `==`, `<>`). |
| `threshold` | Абсолютное число или относительный объект. Обязательно. |
| `severity` | `error`, `warn` или legacy `info`. Переопределяет `dqThresholdViolationLevel`. |

Если запрос порога не вернул строк, измеренное значение — `null`, и ожидание не
может быть выполнено: порог считается нарушенным. Используется только первая строка.

Разрешение severity: `expectation.severity` → `dqThresholdViolationLevel` QM →
`ERROR`. `INFO` считается неблокирующим, как `WARN`.

### 6.3. Относительные пороги

Порог можно задать относительно значения, измеренного в том же прогоне:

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

Исполнитель сохраняет baseline при выполнении тестовых наборов и метрики:

| Ключ baseline | Источник |
|---|---|
| `<testSetKey>` | Первая строка тестового набора. |
| `<testSetKey>.<subMetricName>` | Каждая именованная строка тестового набора. |
| `<qmKey>` | Первая строка метрики. |
| `<qmKey>.<subMetricName>` | Каждая именованная строка метрики. |

`relativeTo` ищется в этой карте, умножается на `factor`, затем сравнивается через
`operator`. Если baseline отсутствует, прогон падает с ошибкой конфигурации, в
которой указаны QM, порог и датасет. Относительные пороги используют только текущий
прогон; истории прошлых запусков нет.

### 6.4. Severity и поведение пайплайна

| Severity | Статус метрики | Пайплайн |
|---|---|---|
| `ERROR` | `FAILED` | Останавливается: `TaskFailedException`. |
| `WARN` | `FAILED` | Продолжается. |
| `INFO` (legacy) | `FAILED` | Продолжается, как `WARN`. |

Если нарушено несколько порогов, достаточно одного `ERROR`, чтобы остановить
пайплайн. Статус `FAILED` публикуется до выброса `TaskFailedException`.

Для integrity-результатов используется severity строки: если хотя бы одна
нарушающая строка имеет `ERROR`, порог блокирующий; если все нарушающие строки
`WARN`, пайплайн продолжается.

---

## 7. Integrity-тестовые наборы

Integrity-тестовый набор управляется метаданными и не требует SQL-скрипта:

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

`dq.integrity_violations_th.sql` читает temp-view метрики по ключу QM:

```sql
select *
from {{ qualityMetricsConfKeyName }}
where value > 0
```

У порога нет `expectation`: каждая нарушающая строка — failure. Колонка `severity`
строки решает, блокирует ли failure пайплайн.

### 7.1. Контракт результата

Integrity-результаты нормализуются к виду:

| Колонка | Значение |
|---|---|
| `subMetricName` | Имя ограничения или колонки. |
| `value` | Количество нарушающих строк (или отсутствующих колонок для schema drift). |
| `severity` | `ERROR` или `WARN`. |

Severity по умолчанию:

| Проверка | Severity |
|---|---|
| Primary key | `ERROR` |
| Unique key | `ERROR` |
| Check constraint | `ERROR` |
| Колонка с `nullable: false` | `ERROR` |
| Foreign key | `WARN` |
| Schema drift | `WARN` |

Foreign key имеет `WARN`, потому что «осиротевшие» строки на границе инкрементальных
загрузок могут быть допустимы. Чтобы сделать проверку блокирующей, добавьте свой
порог/`expectation` или собственный скрипт.

### 7.2. Ограничения `dataQuality` и физический DDL

`constraintLevelCheck` — забота слоя записи. Integrity-исполнитель проверяет каждое
включённое ограничение независимо от того, `construct` это, `dataQuality` или `none`.
Именно это делает режим `dataQuality` полезным:

- writer не создаёт физический DDL;
- DQ всё равно проверяет правило;
- формат таблицы не обязан обеспечивать ограничение.

Если ограничение нужно исключить из DQ, задайте `enabled: false`.

### 7.3. SQL-шаблоны и переопределения

Integrity-проверки рендерятся из SQL-шаблонов в
`sql-scripts/sql-template-<dbtype>/`:

- `primaryKeyCheckIntegrity.sql`
- `foreignKeyCheckIntegrity.sql`
- `uniqueKeyCheckIntegrity.sql`
- `checkConstraintCheckIntegrity.sql`
- `columnNonNullCheckIntegrity.sql`

Шаблон обязан вернуть колонку `value`. `subMetricName` и `severity` необязательны;
исполнитель подставляет имя ограничения/колонки и severity по умолчанию. Используйте
`refCat(...)`, а не жёсткие имена таблиц.

Для FK-проверок исполнитель сравнивает объявленные типы колонок и передаёт
`foreignTypeMismatch` / `foreignTypeMismatchMessage`; стандартный шаблон приводит
колонки источника к типам справочника (`sourceCastTypes`). Несовпадение типов даёт
диагностику с именем ограничения, датасета и колонок вместо голой ошибки Spark.

---

## 8. Статусы, вывод в Kafka и сохранение

### 8.1. Статус метрики

Для каждого QM-конфига исполнитель публикует `RUNNING` в начале, затем `SUCCESS` или
`FAILED`:

| Статус | Когда |
|---|---|
| `RUNNING` | В начале QM-прогона. |
| `SUCCESS` | Ни один порог не нарушен. |
| `FAILED` | Нарушен хотя бы один порог. |
| `ERROR` | Есть в общем enum, этим исполнителем не публикуется. |

Статус публикуется всегда, даже при `save: false`.

### 8.2. Конфигурация Kafka

Префикс продюсера — `yarina.taskexecutor.body.config.dq.kafka.producer`:

| Свойство | Назначение |
|---|---|
| `...metric.status.topic` | Топик статусов метрик (`metric_status` в demo). |
| `...metric.value.topic` | Топик измеренных значений (`metric_value` в demo). |
| `...testSet.status.topic` | Топик статусов тестовых наборов (`metric_test_set_status` в demo). |
| `...properties.<kafka-producer-property>` | Любое свойство Kafka-продюсера, например `properties.bootstrap.servers`. |

Ключ Kafka — `Long` (`metricId` для значений/статуса). Значения — JSON.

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

`MetricDQStatusTestSetDTO` содержит `id`, `metricId` и `status`. Продюсер и топик
настроены, но текущий `QualityMetricRunner` не публикует статусы отдельных тестовых
наборов; публикуются только статус метрики и значения метрики/порогов.

### 8.3. Что сохраняется

| Результат | Когда публикуется |
|---|---|
| Статус метрики | Всегда. |
| Строки `value` метрики | `save: true` и задан `metric`. |
| Измеренные значения порогов | `save: true`, у порога есть `expectation` и значение прочитано. |

Для метрики пустой/отсутствующий `subMetricName` заменяется на `metric`. Для порога
`subMetricName` становится ключ порога.

---

## 9. Как это собрано в demo

В demo DQ-приложение — задача `quality` сценария `spark-dq`:

[`spark-dq.yaml`](../../demo/conf_git/domains/platform/scenarios/spark-dq.yaml):

```text
check → begin → prepare → load → compact → finally
                         └────→ quality ────┘
```

`load` и `quality` ведут в `finally`; `quality` выполняется после `load`. Расписание
[`regular.yaml`](../../demo/conf_git/domains/analytics/schedules/regular.yaml) запускает
`transaction_dds` со сценарием `spark-dq` и передаёт дневной интервал.

Шаблон задачи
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

`sparkTemplate` задаёт процессор (`sparkStandAloneClusterTaskProcessor`), адрес
кластера и Spark-свойства.

### QM-конфиги demo

| Конфиг | Назначение |
|---|---|
| `transaction_dds_qm` | Legacy-порог, проверки валидности, согласованность денормализации, относительная аномалия объёма. |
| `transaction_dds_qm_hybrid` | Те же проверки только через `expectation` (абсолютные и относительные). |
| `transaction_dds_qm_const` | Integrity: PK, FK, nullable-колонки, schema drift. |
| `client_processing_qm_const` | Integrity: PK, UK, nullable-колонки, schema drift справочника. |
| `aggregation_pay_per_client_daily_mart_qm` | Сверка агрегатов витрины с фактами. |
| `aggregation_pay_per_client_daily_mart_qm_const` | Integrity для витрины. |

### Проверки `transaction_dds_qm` в demo

| Порог | Скрипт | Правило | Severity |
|---|---|---|---|
| `non_zero_count_th` | `dq.non_zero_count_th.sql` | Legacy: ноль строк — нарушение. | Уровень QM (`error`) |
| `volume_anomaly_th` | `dq.non_zero_count.sql` | `value >= non_zero_count * 0.5` | `warn` |
| `commission_numeric_th` | `dq.commission_is_numeric.sql` | Нечисловые комиссии `= 0` | `error` |
| `provider_id_format_th` | `dq.provider_id_format.sql` | Невалидные provider id `= 0` | `error` |
| `reg_date_time_range_th` | `dq.reg_date_time_range.sql` | Время вне диапазона `= 0` | `error` |
| `client_name_consistency_th` | `dq.client_name_consistency.sql` | Расхождения денормализации `= 0` | `warn` |

Первый порог — пример обратной совместимости. Остальные демонстрируют абсолютные
ожидания и одно относительное.

---

## 10. Диагностика

- Ошибки загрузки/рендеринга/выполнения SQL оборачиваются с ключом QM, ключом
  тестового набора и датасетом:
  `QM transaction_dds_qm, testSet commission_numeric_th, dataset transaction_dds: ...`.
- Ошибки integrity содержат имя ограничения, его тип, датасет и колонки:
  `Constraint transaction_processing_client_fk (foreign), dataset transaction_dds, column(s) client_id: ...`.
- Несовпадение типов FK добавляет явный префикс с типами источника и справочника.
- Отрендеренный SQL пишется в лог на уровне `DEBUG`; прод-логи остаются читаемыми.
- Отсутствующий `valueColumn`, неподдерживаемый оператор, отсутствующий абсолютный
  порог или недоступный baseline относительного порога — это
  `TaskConfigurationException` с контекстом, а не непонятное падение Spark.
- Статус метрики публикуется как `RUNNING` до выполнения тестовых наборов. Если
  исключение возникает до вычисления порогов (плохой SQL, отсутствующий скрипт,
  плохой шаблон), статус `FAILED` для этого прогона не публикуется; последним
  остаётся `RUNNING`. Диагностику смотрите в логах задачи.

---

## 11. Ограничения

- `QualityMetricsConf.sources` не объединяется с runtime-контекстом шаблонов.
  Дополнительные таблицы для скриптов добавляйте в `sources` датасета.
- Статусы отдельных тестовых наборов не публикуются, хотя Kafka-шаблон и топик есть.
- Относительные пороги используют только значения текущего прогона.
- Порядок обхода `testSets` не гарантирован; не ссылайтесь из одного тестового
  набора на другой.
- `expectation` использует только первую строку результата. Проектируйте SQL так,
  чтобы он возвращал ровно одно числовое значение.
- Типы тестовых наборов `pushDownSQL` и `objectClass` здесь не реализованы.
- DQ-job никогда не создаёт физические ограничения; `constraintLevelCheck` управляет
  только слоем записи, а DQ проверяет включённые ограничения.
- Модуль не хранит историю трендов; он только публикует данные в Kafka.

---

## 12. Чек-лист новой DQ-проверки

1. Добавьте `columnSchema` и ограничения датасета; DQ-ограничения пометьте
   `constraintLevelCheck: dataQuality`.
2. Выведите нужный для join датасет через `sources` целевого датасета.
3. Создайте `kind: Script` SQL, возвращающий `subMetricName` и `value`.
4. Добавьте `QualityMetricsConf` с `metric` (обязателен для config-svc) и, при
   необходимости, подготовительными `testSets`.
5. Добавьте пороги. Для проверок по значению используйте `expectation`; не задавайте
   его только для legacy row-based проверок.
6. Осознанно выбирайте severity: `ERROR` останавливает пайплайн, `WARN` только
   помечает метрику `FAILED`.
7. Задайте `save: true`, если значения нужны для истории/трендов.
8. Добавьте задачу в сценарий и проверьте настройку Kafka-топиков.

## См. также

- [Документация процессора](../../yarina-task-executor-svc/doc-ru/processors.md)
- [Конфигурация датасета](../../yarina-config-svc/doc-ru/content_configuration/datasets.md)
- [Подробное руководство по DQ (RU)](../../doc-ru/dq/README.md)
- [Demo `transaction_dds_qm`](../../demo/conf_git/domains/analytics/quality/metrics/transaction_dds_qm.yaml)
- [Demo датасет `transaction_dds`](../../demo/conf_git/domains/analytics/domains/analytics/datasets/transaction_dds/transaction_dds.yaml)
