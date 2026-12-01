# Тела Spark-процессоров с источником Kafka

Две реализации `ProcessorBody` читают топики Kafka через
[`yarina-spark-kafka-catalog`](../../yarina-spark-kafka-catalog/doc-ru/README.md) и записывают результат
в целевую таблицу Iceberg с помощью шаблона `getMergeDML()`:

| Имя Spring-bean | Класс | Назначение |
|-----------------|-------|------------|
| `continuousKafkaSparkTaskProcessorBody` | [`ContinuousKafkaSparkTaskProcessorBody.java`](../src/main/java/org/yarina/taskexecutor/spark/dataset/datasourcemanipulator/body/ContinuousKafkaSparkTaskProcessorBody.java) | Долгоживущий поток, разбитый на ограниченные микро-батчи; запуск останавливается после `maxIterations` успешных MERGE. |
| `timeBasedKafkaSparkTaskProcessorBody` | [`TimeBasedKafkaSparkTaskProcessorBody.java`](../src/main/java/org/yarina/taskexecutor/spark/dataset/datasourcemanipulator/body/TimeBasedKafkaSparkTaskProcessorBody.java) | Одноразовое чтение интервала из `intervalStartDateTime` / `intervalEndDateTime`. |

Оба тела имеют тот же контракт, что и остальные body: `run(ScheduledTaskDTO)` получает уже
разрешённый `SourceConfDTO` через `ConfigRestClientApi`, а Spark-сессия внедряется один раз при
создании bean. Они **не знают**, вызвали ли их задачей планировщика или streaming-сервисом, и никогда
не вызывают `spark.stop()`.

> Целевые топики Kafka не поддерживаются этими телами. Для записи в Kafka используйте
> [`AppendSQLProcessorBody`](../../yarina-task-executor-api/src/main/java/org/yarina/taskexecutor/api/processor/body/sql/AppendSQLProcessorBody.java)
> с обычным `INSERT INTO mykafka.<topic> ...`. `StreamingMergeProcessorBody` не реализован.

---

## 1. Предварительные требования и поиск источников

Топики Kafka **не** задаются аргументом задачи. Разрешение источников всегда идёт так:

1. `ScheduledTaskDTO.dataSetKeyName` — это **целевой** датасет (тот, который меняем). Находим его в
   `SourceConfDTO.dataSets`.
2. Берём поле `DataSetDTO.sources` целевого датасета. Его ключи — ключи датасетов-источников.
3. Находим каждый ключ в `SourceConfDTO.dataSets`.
4. По `DataSetDTO.dataSourceKeyName` находим `DataSourceDTO` в `SourceConfDTO.dataSources` и
   оставляем только датасеты, у которых `DataSourceDTO.dataSourceType = kafka`. Это и есть
   датасеты-топики; их может быть несколько. Не-Kafka источники игнорируются.

```yaml
dataSets:
  orders_dds:                       # ScheduledTaskDTO.dataSetKeyName
    sources:
      orders_kafka: {}              # датасет-топик
      refunds_kafka: {}             # второй топик допустим
  orders_kafka:
    dataSourceKeyName: mykafka      # DataSourceDTO.keyName, dataSourceType: kafka
    tableName: orders               # имя топика Kafka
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

**Имя каталога — это `DataSourceDTO.keyName` у датасорса с типом `kafka`** (`mykafka` в примере).
Каталог Spark должен быть зарегистрирован именно под этим именем:

```java
.config("spark.sql.catalog.mykafka",
        "org.yarina.spark.kafka.catalog.KafkaTableCatalog")
```

Имя каталога **никогда** не передаётся в `ScheduledTaskDTO.taskProcessorArgs`; оно определяется
только из `DataSourceDTO` датасорса `kafka`.

Остальные требования:

* Тела инжектируют уже имеющийся `ConfigRestClientApi` в каталог через
  `KafkaCatalogConfig.setConfigRestClientApi(...)`. Секреты резолвятся каталогом через
  `SecretResolver` и никогда не пишутся в логи или конфигурацию в открытом виде.
* У каждого Kafka-источника должны быть `tableName` (физическое имя топика) и `columnSchema`, из которого
  каталог строит схему полезной нагрузки. Тела читают таблицу каталога с именем **keyName** датасета
  (`mykafka.orders_kafka` в примере): каталог ищет метаданные через `getDataSetDTO(keyName)`, а
  `tableName` использует только как имя топика. Поэтому `keyName` и `tableName` могут различаться.
  Колонки полезной нагрузки не могут называться `timestamp`, `offset` или `valueSize` — это доступные
  только для чтения колонки брокера (конфликт имён отклоняется без учёта регистра).
* При нескольких Kafka-источниках их схемы должны быть совместимы для union: одноимённые колонки
  должны иметь совместимые типы, отсутствующие колонки заполняются null.
* Целевой `DataSetDTO` должен содержать ограничение `PRIMARY` (или `UNIQUE`). MERGE использует эти
  колонки в `ON (t.k = q.k ...)`, поэтому повторная обработка того же батча идемпотентна.

---

## 2. Непрерывная загрузка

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

| Аргумент | Обязателен | Назначение |
|----------|------------|------------|
| `maxIterations` | **да** | Остановить StreamingQuery после этого числа успешно выполненных MERGE. |
| `maxOffsetsPerTrigger` | одно из двух | Максимум сообщений в микро-батче для каждого топика; передаётся каталогу. |
| `maxBytesPerTrigger` | одно из двух | Лимит байт на микро-батч, применяется к объединённым данным всех топиков в `foreachBatch` через колонку `valueSize`. Хотя бы один из двух лимитов обязателен. |
| `checkpointLocation` | **да** | Стабильный путь чекпоинта Spark. Используйте **один и тот же** путь при повторных запусках. Один запрос/чекпоинт обслуживает все топики цели. |
| `triggerInterval` | нет | Строка `Trigger.ProcessingTime`, например `"5 seconds"`. |
| `startingOffsets` | нет | Начальные офсеты для **нового** чекпоинта (`earliest`, `latest` или JSON с офсетами). После перезапуска чекпоинт имеет приоритет. Отсутствующий чекпоинт всегда означает новый старт и возможный повтор сообщений. |
| `watchdogTimeoutMs` | нет | Таймаут watchdog (по умолчанию 600000 мс). |

### Архитектура и покрываемые юзкейсы

![Юзкейсы ContinuousKafkaSparkTaskProcessorBody](../doc/continuous-kafka-usecases.png)

Исходник диаграммы: [`continuous-kafka-usecases.plantuml`](../doc/continuous-kafka-usecases.plantuml).

### Офсеты, чекпоинт и обработка ошибок

* Офсеты фиксируются **только** чекпоинтом Spark и только после успешного MERGE в целевую таблицу.
  Тело никогда не вызывает `KafkaConsumer.commitSync/commitAsync`.
* Все потоки Kafka помечаются и объединяются в **один** StreamingQuery, поэтому офсеты всех топиков
  фиксируются одним чекпоинтом после успешного MERGE. В `foreachBatch` батч снова разделяется на
  глобальное временное представление по каждому топику: `global_temp.continuous_batch_<batchId>` для
  одного топика или с суффиксом `..._<sourceKey>_<n>` для нескольких. Представления удаляются после батча.
* Глобальное представление необходимо, потому что `foreachBatch` выполняется в клонированной сессии
  запроса, а `SparkExecuteUtilsImpl` исполняет SQL в сессии драйвера.
* MERGE выполняется внутри `foreachBatch`. Если он выбрасывает исключение, оно уходит из колбэка,
  Spark не сдвигает чекпоинт, и батч обрабатывается снова. Благодаря MERGE по `PRIMARY`/`UNIQUE`
  повтор обновляет строки, а не создаёт дубликаты.
* `maxIterations` считает успешные MERGE, а не пустые батчи. Запрос останавливает watchdog-поток в
  `run()`, но никогда не из `foreachBatch`. Гонка остановки с получением офсетов считается штатной
  после достижения счётчика.
* Пустые батчи пропускаются. `maxBytesPerTrigger` добавляет строки в естественном порядке, пока не
  будет превышен лимит; одно сообщение больше лимита всё равно даёт одну строку.

---

## 3. Загрузка по времени

Планировщик передаёт интервал прямо в DTO задачи; ключи интервала в `taskProcessorArgs` не нужны:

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

| Аргумент / поле | Обязательно | Назначение |
|-----------------|-------------|------------|
| `intervalStartDateTime` | **да** | ISO-8601 с смещением, граница **включительная**. |
| `intervalEndDateTime` | **да** | ISO-8601 с смещением, граница **исключительная**. Должна быть позже начала. |
| `timestampColumn` | нет | Колонка фильтра; по умолчанию `timestamp` каталога. |

* Оба значения парсятся **исключительно** `DateTimeUtils.parseDateTimeFormatWithTZ(...)`, а
  логируются через `DateTimeUtils.formatDateTimeFormatWithTZ(...)`. Другие ISO-парсеры не
  используются. Смещения учитываются (`2026-01-01T03:00:00+03:00` = `2026-01-01T00:00:00Z`); некорректный
  или перевёрнутый интервал приводит к ошибке до чтения таблицы.
* Фильтрация идёт по **времени брокера Kafka** (доступная только для чтения колонка `timestamp`), а не
  по event-time в JSON. Интервал полуоткрытый: `[start, end)`.
* Каждый топик читается один раз **сегментом на стороне брокера**
  `[intervalStartDateTime, intervalEndDateTime)`: тело передаёт `startingTimestamp`/`endingTimestamp`
  (отформатированные через `DateTimeUtils`) в `spark.read().table(...)`, а
  `yarina-spark-kafka-catalog` разрешает их через `KafkaConsumer.offsetsForTimes`. В Spark попадает
  только этот сегмент, а не весь топик. Требуется версия `yarina-spark-kafka-catalog` с поддержкой
  time-index; при её отсутствии выбрасывается `TaskConfigurationException`, а не тихий fallback на
  полное чтение.
* После выбора сегмента брокером тот же полуоткрытый фильтр применяется повторно в Spark как страховка
  (округление до мс, более широкий сегмент от каталога или регрессия). В лог пишутся
  `intervalStart`, `intervalEnd`, `sourceKey`, `catalogName` и число строк до/после фильтра.
* Нет StreamingQuery, чекпоинта и коммита офсетов. Каждый топик регистрируется как
  `global_temp.time_batch_<uuid>` (с суффиксом `<sourceKey>_<n>` для нескольких топиков) и удаляется
  после MERGE.
* Повторный запуск того же интервала читает те же сообщения; корректность обеспечивает идемпотентный
  MERGE по ключу `PRIMARY`/`UNIQUE`. Сообщения должны содержать метку времени брокера
  (`offsetsForTimes`).

---

## 4. Как строится MERGE

Оба тела идут тем же путём, что и остальные SQL-тела:

1. Разрешают цель и все датасеты-топики Kafka из `SourceConfDTO`, как описано выше.
2. Рендерят модель цели через `JinJavaFactory` с глобальными переменными, конфигурацией источников и
   `ScheduledTaskDTO`. Скрипт режется по `SystemVarKeys.SCRIPT_DELIMITER` (`"\n;"`): пре-скрипты
   выполняются первыми, последняя команда подставляется в `{{ script }}` шаблона `getMergeDML()`.
3. Все рендеренные `ref(...)` / `refCat(...)` **каждого** Kafka-источника заменяются на его глобальное
   временное представление, поэтому MERGE читает только текущие батчи, а не весь объём топиков.
   Модель может ссылаться на несколько топиков, например
   `SELECT ... FROM {{ refCat('orders_kafka') }} UNION ALL SELECT ... FROM {{ refCat('refunds_kafka') }}`.
4. `extractMergeOn` разворачивает колонки `PRIMARY`/`UNIQUE` в `t.k = q.k AND ...`, а
   `SQLTemplateFactory.getMergeDML()` даёт финальный MERGE (например, `MERGE INTO ... USING (...)`).

---

## 5. Тесты

```bash
# Юнит-тесты: поиск источников, имя каталога, представление, фильтр по времени, лимит байт
mvn -pl yarina-task-executor-spark-dataset-app -am \
  -Dtest=KafkaSparkProcessorBodyTest -Dsurefire.failIfNoSpecifiedTests=false test

# Интеграционные тесты (Docker + Testcontainers Kafka)
mvn -pl yarina-task-executor-spark-dataset-app -am -Dyarina.kafka.it=true \
  -Dtest=KafkaProcessorBodyIT,KafkaSQLProcessorWriteIT -Dsurefire.failIfNoSpecifiedTests=false test
```

E2E-тест проверяет фильтрацию по времени брокера, загрузку нескольких топиков и идемпотентность для
time-based тела, а также `maxIterations` и отсутствие повторной обработки при неизменном чекпоинте для
continuous тела.
