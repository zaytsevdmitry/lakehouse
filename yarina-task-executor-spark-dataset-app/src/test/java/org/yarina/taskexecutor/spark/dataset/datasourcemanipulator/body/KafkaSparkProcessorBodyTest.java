/*
 * "Yarina dataset self service" - the services set for managing data changes based on a metadata-driven approach
 * Copyright (C) 2026  Dmitry Zaytsev https://github.com/zaytsevdmitry/yarina
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0.txt
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.yarina.taskexecutor.spark.dataset.datasourcemanipulator.body;

import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.RowFactory;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.Metadata;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yarina.client.api.constant.Types;
import org.yarina.client.api.dto.configs.dataset.ColumnDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetSourceDTO;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskDTO;
import org.yarina.client.api.dto.task.SourceConfDTO;
import org.yarina.client.api.exception.TaskConfigurationException;
import org.yarina.client.api.utils.DateTimeUtils;
import org.yarina.client.rest.config.ConfigRestClientApi;
import org.yarina.jinja.java.JinJavaFactory;
import org.yarina.jinja.java.JinJavaUtils;
import org.yarina.spark.kafka.catalog.KafkaTableCatalog;
import org.yarina.spark.kafka.catalog.KafkaTableSchema;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Unit tests for target-based Kafka source discovery, view wiring and batch boundaries. */
class KafkaSparkProcessorBodyTest {

    private static final String CATALOG = "mykafka";
    private static final String ICEBERG = "yarinastorage";
    private static final String TARGET = "orders_dds";

    private static SparkSession spark;

    @BeforeAll
    static void setUpSpark() {
        spark = SparkSession.builder()
                .master("local[1]")
                .appName("KafkaSparkProcessorBodyTest")
                .config("spark.ui.enabled", "false")
                .config("spark.sql.shuffle.partitions", "1")
                .config("spark.sql.catalog." + CATALOG, KafkaTableCatalog.class.getName())
                .getOrCreate();
    }

    @AfterAll
    static void stopSpark() {
        if (spark != null) {
            spark.stop();
        }
    }

    @Test
    void kafkaSourcesAreResolvedFromTargetSourcesAndOnlyKafkaDataSources() throws Exception {
        DataSetDTO orders = dataSet("orders", CATALOG);
        DataSetDTO payments = dataSet("payments", CATALOG);
        DataSetDTO staging = dataSet("staging", ICEBERG);
        SourceConfDTO conf = sourceConf(TARGET, List.of("orders", "payments", "staging"),
                List.of(orders, payments, staging));

        KafkaSparkProcessorBodyAbstract.KafkaSourceResolution resolution =
                body(mock(ConfigRestClientApi.class)).resolveKafkaSources(conf, task(Map.of()));
        List<KafkaSparkProcessorBodyAbstract.KafkaSource> sources = resolution.sources();

        assertEquals(List.of("orders", "payments"),
                sources.stream().map(KafkaSparkProcessorBodyAbstract.KafkaSource::keyName).toList());
        assertEquals(CATALOG + ".orders", sources.get(0).sourceTable());
        assertEquals(CATALOG + ".payments", sources.get(1).sourceTable());
        assertEquals(CATALOG, sources.get(0).catalogName());
        assertEquals(Types.DataSourceType.KAFKA, sources.get(0).dataSource().getDataSourceType());
        assertFalse(resolution.sourceKeyColumn().isBlank());

        ColumnDTO badColumn = new ColumnDTO();
        badColumn.setName(KafkaTableSchema.COLUMN_TIMESTAMP);
        badColumn.setDataType("timestamp");
        orders.setColumnSchema(List.of(badColumn));
        assertThrows(TaskConfigurationException.class,
                () -> body(mock(ConfigRestClientApi.class)).resolveKafkaSources(conf, task(Map.of())));
    }

    @Test
    void kafkaSourcesRejectMissingTargetAndDatasetsWithoutKafkaSources() throws Exception {
        TimeBasedKafkaSparkTaskProcessorBody body = body(mock(ConfigRestClientApi.class));
        DataSetDTO staging = dataSet("staging", ICEBERG);
        SourceConfDTO conf = sourceConf(TARGET, List.of("staging"), List.of(staging));

        assertThrows(TaskConfigurationException.class,
                () -> body.resolveKafkaSources(conf, task(Map.of())));

        ScheduledTaskDTO missingTarget = task(Map.of());
        missingTarget.setDataSetKeyName("unknown_target");
        assertThrows(TaskConfigurationException.class,
                () -> body.resolveKafkaSources(conf, missingTarget));

        SourceConfDTO emptySources = sourceConf(TARGET, List.of(), List.of(dataSet("orders", CATALOG)));
        assertThrows(TaskConfigurationException.class,
                () -> body.resolveKafkaSources(emptySources, task(Map.of())));
    }

    @Test
    void catalogTableUsesDatasetKeyNameWhileTopicComesFromTableName() throws Exception {
        // Mirrors the demo config: keyName=metric_status_kafka, tableName=metric_status.
        DataSetDTO orders = dataSet("orders_kafka", CATALOG);
        orders.setTableName("orders");
        SourceConfDTO conf = sourceConf(TARGET, List.of("orders_kafka"), List.of(orders));

        KafkaSparkProcessorBodyAbstract.KafkaSource source =
                body(mock(ConfigRestClientApi.class)).resolveKafkaSources(conf, task(Map.of()))
                        .sources().get(0);

        assertEquals(CATALOG + ".orders_kafka", source.sourceTable());
        assertEquals("orders", source.dataSet().getTableName());
    }

    @Test
    void kafkaCatalogNameIsKafkaDataSourceKeyName() throws Exception {
        DataSourceDTO kafka = kafkaDataSource(CATALOG);
        DataSourceDTO iceberg = new DataSourceDTO();
        iceberg.setKeyName(ICEBERG);
        iceberg.setDataSourceType(Types.DataSourceType.ICEBERG);
        TimeBasedKafkaSparkTaskProcessorBody body = body(mock(ConfigRestClientApi.class));

        assertEquals(CATALOG, body.kafkaCatalogName(kafka));
        assertThrows(TaskConfigurationException.class, () -> body.kafkaCatalogName(iceberg));
        DataSourceDTO withoutKey = new DataSourceDTO();
        withoutKey.setDataSourceType(Types.DataSourceType.KAFKA);
        assertThrows(TaskConfigurationException.class, () -> body.kafkaCatalogName(withoutKey));
    }

    @Test
    void sourceRefsAreReplacedForEveryKafkaSource() throws Exception {
        DataSourceDTO kafka = kafkaDataSource(CATALOG);
        DataSetDTO orders = dataSet("orders", CATALOG);
        orders.setDatabaseSchemaName("public");
        DataSetDTO payments = dataSet("payments", CATALOG);
        payments.setDatabaseSchemaName("public");
        SourceConfDTO conf = sourceConf(TARGET, List.of("orders", "payments"), List.of(orders, payments));

        JinJavaUtils jinja = JinJavaFactory.getJinJavaUtils(new HashMap<>(), conf, task(Map.of()));
        String model = "SELECT * FROM {{ refCat('orders') }} a JOIN {{ refCat('payments') }} b ON a.uid = b.uid";
        String rendered = jinja.render(model);
        assertTrue(rendered.contains(CATALOG + ".public.orders"));
        assertTrue(rendered.contains(CATALOG + ".public.payments"));

        List<KafkaSparkProcessorBodyAbstract.KafkaSource> sources =
                body(mock(ConfigRestClientApi.class)).resolveKafkaSources(conf, task(Map.of())).sources();
        Map<String, String> views = Map.of(
                "orders", "global_temp.time_batch_1_orders_1",
                "payments", "global_temp.time_batch_1_payments_2");
        String replaced = body(mock(ConfigRestClientApi.class)).replaceSourceRefs(rendered, jinja, sources, views);

        assertTrue(replaced.contains("global_temp.time_batch_1_orders_1"));
        assertTrue(replaced.contains("global_temp.time_batch_1_payments_2"));
        assertFalse(replaced.contains(CATALOG + ".public.orders"));
        assertFalse(replaced.contains(CATALOG + ".public.payments"));
    }

    @Test
    void brokerTimestampFilterIsHalfOpenAndUsesBrokerTimestamp() {
        StructType schema = new StructType(new StructField[]{
                new StructField("uid", DataTypes.StringType, false, Metadata.empty()),
                new StructField("timestamp", DataTypes.TimestampType, true, Metadata.empty()),
                new StructField("event_time", DataTypes.TimestampType, true, Metadata.empty())
        });
        OffsetDateTime start = OffsetDateTime.parse("2026-01-01T00:00:00Z");
        OffsetDateTime end = OffsetDateTime.parse("2026-01-02T00:00:00Z");
        // Use Instants so the test is independent of the JVM/Spark session time zone.
        Timestamp inside = Timestamp.from(start.plusHours(12).toInstant());
        Timestamp outside = Timestamp.from(end.plusHours(12).toInstant());
        Timestamp startValue = Timestamp.from(start.toInstant());
        Timestamp endValue = Timestamp.from(end.toInstant());

        Dataset<Row> df = spark.createDataFrame(List.of(
                RowFactory.create("broker-inside-event-outside", inside, outside),
                RowFactory.create("broker-outside-event-inside", outside, inside),
                RowFactory.create("at-start", startValue, outside),
                RowFactory.create("at-end", endValue, inside)
        ), schema);

        TimeBasedKafkaSparkTaskProcessorBody body = body(mock(ConfigRestClientApi.class));
        Dataset<Row> filtered = body.filterByBrokerTimestamp(df, "timestamp", start, end);

        assertEquals(2, filtered.count());
        List<String> uids = filtered.select("uid").collectAsList().stream()
                .map(r -> r.getString(0)).toList();
        assertTrue(uids.contains("broker-inside-event-outside"));
        assertTrue(uids.contains("at-start"));
        assertFalse(uids.contains("broker-outside-event-inside"));
        assertFalse(uids.contains("at-end"));
    }

    @Test
    void taggedSourcesAreUnionedAndSplitBackIntoTopics() throws Exception {
        DataSetDTO orders = dataSet("orders", CATALOG);
        DataSetDTO payments = dataSet("payments", CATALOG);
        SourceConfDTO conf = sourceConf(TARGET, List.of("orders", "payments"), List.of(orders, payments));
        List<KafkaSparkProcessorBodyAbstract.KafkaSource> sources =
                body(mock(ConfigRestClientApi.class)).resolveKafkaSources(conf, task(Map.of())).sources();
        String sourceKeyColumn = "__yarina_kafka_source_key";

        StructType ordersSchema = new StructType(new StructField[]{
                new StructField("uid", DataTypes.StringType, false, Metadata.empty()),
                new StructField("valueSize", DataTypes.LongType, false, Metadata.empty())
        });
        StructType paymentsSchema = new StructType(new StructField[]{
                new StructField("uid", DataTypes.StringType, false, Metadata.empty()),
                new StructField("valueSize", DataTypes.LongType, false, Metadata.empty()),
                new StructField("customer", DataTypes.StringType, true, Metadata.empty())
        });
        Dataset<Row> ordersBatch = spark.createDataFrame(List.of(
                RowFactory.create("o1", 3L), RowFactory.create("o2", 4L)), ordersSchema);
        Dataset<Row> paymentsBatch = spark.createDataFrame(List.of(
                RowFactory.create("p1", 5L, "c1")), paymentsSchema);

        TimeBasedKafkaSparkTaskProcessorBody body = body(mock(ConfigRestClientApi.class));
        Dataset<Row> union = body.unionSources(List.of(
                body.tagSource(ordersBatch, sourceKeyColumn, "orders"),
                body.tagSource(paymentsBatch, sourceKeyColumn, "payments")));
        Map<String, Dataset<Row>> partitions = body.splitBatches(union, sources, sourceKeyColumn);

        assertEquals(2, partitions.get("orders").count());
        assertEquals(1, partitions.get("payments").count());
        assertFalse(java.util.Arrays.asList(partitions.get("orders").columns()).contains(sourceKeyColumn));
        assertTrue(java.util.Arrays.asList(partitions.get("payments").columns()).contains("customer"));
    }

    @Test
    void maxBytesPerTriggerLimitsRowsByValueSize() {
        StructType schema = new StructType(new StructField[]{
                new StructField("uid", DataTypes.StringType, false, Metadata.empty()),
                new StructField("valueSize", DataTypes.LongType, false, Metadata.empty())
        });
        Dataset<Row> df = spark.createDataFrame(List.of(
                RowFactory.create("a", 3L),
                RowFactory.create("b", 4L),
                RowFactory.create("c", 5L)
        ), schema);

        ContinuousKafkaSparkTaskProcessorBody body =
                new ContinuousKafkaSparkTaskProcessorBody(mock(ConfigRestClientApi.class), spark, null, null);
        assertEquals(2, body.limitByBytes(df, 7L).count());
        assertEquals(3, body.limitByBytes(df, 100L).count());
    }

    @Test
    void timeBasedValidatesIntervalBeforeReadingAnything() {
        TimeBasedKafkaSparkTaskProcessorBody body = body(mock(ConfigRestClientApi.class));

        ScheduledTaskDTO missingStart = task(Map.of());
        missingStart.setIntervalStartDateTime(null);
        missingStart.setIntervalEndDateTime("2026-01-02T00:00:00Z");
        assertThrows(TaskConfigurationException.class, () -> body.run(missingStart));

        ScheduledTaskDTO invalid = task(Map.of());
        invalid.setIntervalStartDateTime("not-an-iso-datetime");
        invalid.setIntervalEndDateTime("2026-01-02T00:00:00Z");
        assertThrows(TaskConfigurationException.class, () -> body.run(invalid));

        ScheduledTaskDTO reversed = task(Map.of());
        reversed.setIntervalStartDateTime("2026-01-02T00:00:00Z");
        reversed.setIntervalEndDateTime("2026-01-01T00:00:00Z");
        assertThrows(TaskConfigurationException.class, () -> body.run(reversed));

        // DateTimeUtils is the single ISO parser used by the body.
        assertEquals(OffsetDateTime.parse("2026-01-01T00:00:00Z"),
                DateTimeUtils.parseDateTimeFormatWithTZ("2026-01-01T00:00:00+00:00"));
    }

    @Test
    void continuousRequiresBoundedIterationsAndCheckpoint() {
        ContinuousKafkaSparkTaskProcessorBody body =
                new ContinuousKafkaSparkTaskProcessorBody(mock(ConfigRestClientApi.class), spark, null, null);

        assertThrows(TaskConfigurationException.class, () -> body.run(task(Map.of())));

        assertThrows(TaskConfigurationException.class, () -> body.run(task(Map.of(
                ContinuousKafkaSparkTaskProcessorBody.ARG_MAX_ITERATIONS, "2"))));

        assertThrows(TaskConfigurationException.class, () -> body.run(task(Map.of(
                ContinuousKafkaSparkTaskProcessorBody.ARG_MAX_ITERATIONS, "2",
                ContinuousKafkaSparkTaskProcessorBody.ARG_MAX_OFFSETS_PER_TRIGGER, "10"))));

        assertThrows(TaskConfigurationException.class, () -> body.run(task(Map.of(
                ContinuousKafkaSparkTaskProcessorBody.ARG_MAX_ITERATIONS, "0",
                ContinuousKafkaSparkTaskProcessorBody.ARG_MAX_OFFSETS_PER_TRIGGER, "10",
                ContinuousKafkaSparkTaskProcessorBody.ARG_CHECKPOINT_LOCATION, "/tmp/checkpoint"))));
    }

    private TimeBasedKafkaSparkTaskProcessorBody body(ConfigRestClientApi config) {
        return new TimeBasedKafkaSparkTaskProcessorBody(config, spark, null, null);
    }

    private ScheduledTaskDTO task(Map<String, String> args) {
        ScheduledTaskDTO task = new ScheduledTaskDTO();
        task.setName("kafka-test-task");
        task.setDataSetKeyName(TARGET);
        task.setTaskProcessorArgs(new HashMap<>(args));
        task.setIntervalStartDateTime("2026-01-01T00:00:00Z");
        task.setIntervalEndDateTime("2026-01-02T00:00:00Z");
        return task;
    }

    private SourceConfDTO sourceConf(String targetKey, List<String> sourceKeys, List<DataSetDTO> sourceDataSets) {
        DataSetDTO target = dataSet(targetKey, ICEBERG);
        target.setDatabaseSchemaName("public");
        for (String sourceKey : sourceKeys) {
            target.getSources().put(sourceKey, new DataSetSourceDTO());
        }
        SourceConfDTO conf = new SourceConfDTO();
        conf.setTargetDataSetKeyName(targetKey);
        conf.getDataSets().put(targetKey, target);
        for (DataSetDTO dataSet : sourceDataSets) {
            conf.getDataSets().put(dataSet.getKeyName(), dataSet);
        }
        conf.getDataSources().put(CATALOG, kafkaDataSource(CATALOG));
        DataSourceDTO icebergDataSource = new DataSourceDTO();
        icebergDataSource.setKeyName(ICEBERG);
        icebergDataSource.setDataSourceType(Types.DataSourceType.ICEBERG);
        conf.getDataSources().put(ICEBERG, icebergDataSource);
        return conf;
    }

    private DataSetDTO dataSet(String keyName, String dataSourceKeyName) {
        DataSetDTO dataSet = new DataSetDTO();
        dataSet.setKeyName(keyName);
        dataSet.setDataSourceKeyName(dataSourceKeyName);
        dataSet.setTableName(keyName);
        dataSet.setDatabaseSchemaName("");
        dataSet.setColumnSchema(new ArrayList<>());
        dataSet.setProperties(new LinkedHashMap<>());
        return dataSet;
    }

    private DataSourceDTO kafkaDataSource(String keyName) {
        DataSourceDTO dataSource = new DataSourceDTO();
        dataSource.setKeyName(keyName);
        dataSource.setDataSourceType(Types.DataSourceType.KAFKA);
        return dataSource;
    }
}
