# yarina-spark-kafka-catalog

DataSource V2 каталог Spark, который представляет топики Kafka как обычные таблицы Spark. Метаданные
таблицы загружаются из `DataSetDTO` / `DataSourceDTO` Yarina, поэтому схема и параметры подключения
управляются в том же хранилище метаданных, что и остальные компоненты платформы.

Примеры использования:

```java
spark.readStream().table("mykafka.orders");
spark.read().table("mykafka.orders");
rows.writeTo("mykafka.orders_copy").option("key.column", "uid").append();
spark.sql("INSERT INTO mykafka.orders_copy SELECT uid, amount FROM mykafka.orders");
```

Каталог работает **только на чтение/запись**: поддерживается `loadTable`, но `listTables`,
`CREATE TABLE`, `ALTER TABLE`, `DROP TABLE` и `RENAME TABLE` намеренно не реализованы.

---

## 1. Требования

| Требование | Примечание |
|------------|-----------|
| Spark 3.5.x, Scala 2.12 | Сборка выполнена против `spark-sql_2.12:3.5.8`. |
| Java 17 | Та же целевая версия, что и у родительского проекта. |
| Брокер Kafka | Для обмена с брокером используется `kafka-clients:3.7.1`. |
| API метаданных Yarina | В JVM драйвера должна быть доступна реализация `ConfigRestClientApi`. |
| `spark-sql-kafka-0-10_2.12:3.5.8` | Закреплён как `provided`-зависимость для совместимости classpath. Чтение и запись идут напрямую через Kafka client API, а не через внутренний `KafkaSourceProvider` Spark. |

---

## 2. Установка и регистрация

Добавьте модуль в приложение Spark:

```xml
<dependency>
    <groupId>yarina</groupId>
    <artifactId>yarina-spark-kafka-catalog</artifactId>
    <version>${yarina.version}</version>
</dependency>
```

Зарегистрируйте каталог в сессии Spark:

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

Если приложение Spark уже владеет настроенным бином `ConfigRestClientApi`, его можно внедрить
напрямую вместо создания через reflection:

```java
KafkaCatalogConfig.setConfigRestClientApi(configRestClientApi);
```

Внедрённый клиент имеет приоритет над опцией `configRestClientApi`. Метод
`KafkaCatalogConfig.clearConfigRestClientApi()` предназначен только для тестов.

### Соответствие метаданных Yarina

Для таблицы `mykafka.orders`:

1. `ConfigRestClientApi.getDataSetDTO("orders")` должен вернуть `DataSetDTO`. Имя таблицы — это
   **`keyName` датасета**, а не его `tableName`.
   - `keyName` — ключ метаданных и имя таблицы каталога. Он может отличаться от `tableName`, когда
     Kafka-источник и другой датасет имеют одинаковое физическое имя таблицы.
   - `tableName` (если задан) — **физический топик Kafka**, который читает эта таблица; если поле
     пустое, каталог использует имя таблицы.
   - `columnSchema` задаёт схему Spark; заполняйте `ColumnDTO.order`, чтобы зафиксировать порядок колонок.
   - `dataSourceKeyName` ссылается на `DataSourceDTO` с `dataSourceType = kafka`; другие типы
     отклоняются с `IllegalArgumentException`.
   - `properties` могут содержать дополнительные опции, например `key.column` или настройки Kafka-клиента.
2. `ConfigRestClientApi.getDataSourceDTO(dataSourceKeyName)` должен вернуть `DataSourceDTO`.
   - `databaseProtocol` по возможности должен быть `kafka`.
   - `service.host` / `service.port` или `service.properties["bootstrap.servers"]` задают брокеры.
   - `service.properties` могут содержать любые опции Kafka consumer/producer.
   - Ключи с префиксом `kafka.` нормализуются путём удаления префикса.

Загруженные таблицы кэшируются на `table.cache.ttl.ms` (по умолчанию 300000 мс / 5 минут). Для
принудительной перезагрузки метаданных вызовите `KafkaTableCatalog.clearCache()`. Дополнительно
существует кэш схемы по `DataSetDTO.keyName`: после изменения схемы на месте вызовите
`KafkaSchemaResolver.invalidate(dataSetKey)` (или перезапустите JVM).

---

## 3. Чтение

```java
// Потоковое чтение: startingOffsets по умолчанию earliest.
Dataset<Row> orders = spark.readStream()
        .option("startingOffsets", "earliest")
        .option("maxOffsetsPerTrigger", "10000")
        .table("mykafka.orders");

// Пакетное чтение: по умолчанию earliest..latest.
Dataset<Row> snapshot = spark.read()
        .option("startingOffsets", "earliest")
        .option("endingOffsets", "latest")
        .table("mykafka.orders");
```

Опции офсетов принимают `earliest`, `latest` или JSON-карту вида
`{"orders":{"0":120,"1":75}}` (конечный офсет не включается). `maxOffsetsPerTrigger` действует только
для micro-batch чтения: партиции обрабатываются в порядке возрастания, и лимит распределяется между
ними.

### Индекс по времени брокера (только пакетное чтение)

Для больших топиков брокер может выбрать сегмент до передачи данных в Spark:

```java
Dataset<Row> snapshot = spark.read()
    .option("startingTimestamp", "2026-01-01T00:00:00+00:00")
    .option("endingTimestamp", "2026-01-02T00:00:00+00:00")
    .table("mykafka.orders");
```

| Опция | Формат | Семантика |
|-------|--------|-----------|
| `startingTimestamp` | ISO-8601 **со смещением** (например, `2026-01-01T00:00:00+00:00`) или epoch ms | Включительная нижняя граница по времени брокера. Для партиции — первый офсет с `timestamp >= start`. |
| `endingTimestamp` | ISO-8601 со смещением или epoch ms | Исключительная верхняя граница. Для партиции — первый офсет с `timestamp >= end`; он сам **не** читается. |

* Сегмент `[start, end)` вычисляется по каждой партиции на драйвере через
  `KafkaConsumer.offsetsForTimes`. Если задан только `startingTimestamp`, конец — текущий конец лога;
  если только `endingTimestamp`, начало — начало лога. Если не задано ни одного, работают обычные
  `startingOffsets`/`endingOffsets`.
* Временна́я граница несовместима с **другой** явно заданной границей офсетов: например,
  `startingTimestamp` + `startingOffsets=42` приводит к `IllegalArgumentException`. Неявные значения
  по умолчанию `startingOffsets=earliest` / `endingOffsets=latest` допустимы.
* `startingTimestamp == endingTimestamp` даёт пустой сегмент (0 строк); начало позже конца — ошибка.
  `startingTimestamp` в будущем даёт 0 строк, а `endingTimestamp` за концом лога просто включает все
  сообщения до конца лога.
* Партиции, в которых нет офсета после `start`, пропускаются; `null` для верхней границы означает
  текущий конец лога. Если у сообщений нет метки времени, выводится warning: `offsetsForTimes`
  требует timestamp. Обычно Kafka сам ставит `CreateTime`, но producer, явно отправляющий сообщение
  без метки времени, делает индексацию невозможной.
* Опции работают **только с batch-чтением**: `spark.readStream().table(...)` с любой из них выбрасывает
  `UnsupportedOperationException`. Повторное применение того же окна к каждому микро-батчу привело бы
  к тихой потере данных. Для потока используйте чекпоинт офсетов.

Значение каждого сообщения Kafka должно быть JSON-объектом, поля которого соответствуют схеме
набора данных. Ключ сообщения при чтении игнорируется. Определение схемы поддерживает типовые
скалярные типы, `decimal(p,s)`, массивы, структуры и `map<string,string>`; см. раздел об ограничениях
формата значения.

### Синтетические колонки брокера

В схему каждой таблицы после полей полезной нагрузки добавляются три **доступные только для чтения**
колонки метаданных:

| Колонка | Тип Spark | Значение |
|---------|-----------|----------|
| `timestamp` | `TimestampType` | `ConsumerRecord.timestamp()` (миллисекунды брокера, преобразованные в микросекунды Spark); `null`, если метка времени отрицательная/отсутствует. |
| `offset` | `LongType` | `ConsumerRecord.offset()`. |
| `valueSize` | `LongType` | Размер `ConsumerRecord.value()` в байтах, `0` для null-значения. |

Эти поля помечаются метаданными поля с ключом `yarina.kafka.synthetic` и никогда не берутся из JSON.
При записи они исключаются из значения сообщения: `INSERT INTO ... SELECT * FROM mykafka.orders` **не**
сохраняет `timestamp`, `offset` и `valueSize` в новой записи. Поэтому `SELECT *` безопасен — в том
числе для фильтрации по времени (например, `WHERE timestamp > ...`) и копирования строк между
топиками. Таблица объявляет `ACCEPT_ANY_SCHEMA`, поэтому при записи можно передать только подмножество
колонок. Колонки полезной нагрузки не могут использовать эти имена (конфликт проверяется без учёта
регистра), и `key.column` не может ссылаться на них.

---

## 4. Запись

```java
rows.writeTo("mykafka.orders_copy")
        .option("key.column", "uid")
        .option("value.format", "json")
        .append();

spark.sql("INSERT INTO mykafka.orders_copy SELECT uid, amount FROM mykafka.orders");
```

Потоковая запись доступна через V2 streaming write API Spark (`writeStream.toTable(...)`).
Опции записи:

| Опция | По умолчанию | Описание |
|-------|--------------|----------|
| `key.column` | нет | Колонка, используемая как ключ сообщения Kafka (UTF-8 байты строки). Без неё ключ равен `null`. Для `INSERT INTO` укажите опцию в свойствах целевого набора данных, так как в SQL нет DataFrame-опций. |
| `value.format` | `json` | Реализован только `json`. |
| `topic` | имя таблицы | Переопределяет целевой топик для этой записи. |
| `acks`, `enable.idempotence`, `retries` и др. | `all`, `true`, `3` | Стандартные опции Kafka producer. |

В значение сообщения записывается JSON-объект из колонок полезной нагрузки. Синтетические колонки
брокера (`timestamp`, `offset`, `valueSize`) при записи игнорируются, в том числе при `SELECT *`.
Не-nullable колонки не могут быть null; nullable null записывается как JSON `null`.

---

## 5. Секреты

Никогда не храните пароль открытым текстом в `sasl.jaas.config`, опциях каталога или метаданных.
Настройте провайдер секретов Yarina:

```properties
spark.sql.catalog.mykafka.security.protocol=SASL_SSL
spark.sql.catalog.mykafka.sasl.mechanism=PLAIN
spark.sql.catalog.mykafka.sasl.username=alice
spark.sql.catalog.mykafka.secretProvider=com.acme.security.BaoJdbcSecretProvider
spark.sql.catalog.mykafka.secret-key=secret/data/kafka:password
# Дополнительные параметры провайдера:
spark.sql.catalog.mykafka.vault-url=https://vault.example.com:8200
spark.sql.catalog.mykafka.vault-role=kafka-reader
```

`KafkaOptionsResolver` заменяет переданный JAAS-конфиг на
`... password="${yarina.sasl.password}";` при формировании опций таблицы. Плейсхолдер раскрывается
в реальное значение только в `KafkaConsumerFactory` / `KafkaProducerFactory` непосредственно перед
созданием клиента. Ключи провайдера удаляются, а карта опций маскируется для логов через
`KafkaOptionsResolver.sanitized(...)`. Если плейсхолдер присутствует, а провайдер не настроен,
создание клиента завершается `SecurityException`.

---

## 6. Гарантии доставки

* Producer по умолчанию использует `acks=all`, `enable.idempotence=true` и повторные отправки.
* Запись считается зафиксированной только после `producer.flush()` и успешного подтверждения всех
  futures отправки.
* Kafka не умеет откатывать записи: `abort()` только пишет предупреждение в лог, поэтому повтор
  задачи Spark может привести к дубликатам. Доставка гарантируется **не менее одного раза**, но не
  «ровно один раз» с помощью Kafka transactions.
* Если идемпотентный producer недоступен (старый брокер, неподдерживаемая конфигурация), фабрика
  пишет предупреждение и переключается на `acks=all` без идемпотентности. Дедупликация в этом случае
  является задачей потребителя.
* Producer кэшируется по ключу источника данных и списку брокеров; секрет не входит в ключ кэша.

---

## 7. Ограничения формата значения

* **Avro не поддерживается** в текущей версии. Чтение и запись выполняются только для JSON-значений.
* Типы набора данных `json`, `struct` и `object` представляются как Spark `StringType`: исходный JSON
  сохраняется как строка без разбора во вложенную структуру.
* `map<k,v>` представляется как `MapType(StringType, StringType)` независимо от объявленных типов
  ключа и значения. Вложенные map не поддерживаются JSON-сериализатором.
* Временные метки сериализуются в ISO-8601 UTC и читаются из ISO-8601-текста или epoch
  миллисекунд/микросекунд. Даты используют формат `YYYY-MM-DD`, бинарные данные — Base64.
* `startingOffsets` / `endingOffsets` используются пакетным чтением, `startingOffsets` — потоковым;
  после перезапуска офсеты из чекпоинта имеют приоритет над настроенным значением.
* `startingTimestamp` / `endingTimestamp` доступны только в batch; потоковое чтение отклоняет их с
  `UnsupportedOperationException`. Они требуют метки времени сообщения (`offsetsForTimes`).

---

## 8. Тесты

```bash
# Модульные тесты (Docker не нужен)
mvn -pl yarina-spark-kafka-catalog test

# Интеграционные тесты с Testcontainers Kafka и локальной сессией Spark
mvn -pl yarina-spark-kafka-catalog \
  -Dyarina.kafka.it=true -Dtest=KafkaCatalogIT test
```

Интеграционный тест проверяет потоковое чтение с выводом схемы, пакетную запись с ключом сообщения
и `INSERT INTO` из одного топика Kafka в другой.
