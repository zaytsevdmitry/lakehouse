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

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.spark.sql.SparkSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;
import org.yarina.client.api.constant.Types;
import org.yarina.client.api.dto.common.SQLTemplateDTO;
import org.yarina.client.api.dto.configs.dataset.ColumnDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetConstraintDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetSourceDTO;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.configs.datasource.ServiceDTO;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskDTO;
import org.yarina.client.api.dto.task.SourceConfDTO;
import org.yarina.client.api.exception.TaskFailedException;
import org.yarina.client.api.utils.DtoMergeUtils;
import org.yarina.client.rest.config.ConfigRestClientApi;
import org.yarina.spark.kafka.catalog.KafkaCatalogConfig;
import org.yarina.spark.kafka.catalog.KafkaTableCatalog;
import org.yarina.taskexecutor.api.factory.SQLTemplateFactory;
import org.yarina.taskexecutor.spark.dataset.datasourcemanipulator.SparkDataSourceManipulatorFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * End-to-end tests for the two Kafka-source bodies: Kafka (Testcontainers) -> catalog -> MERGE -> Iceberg.
 *
 * <p>Each target declares its topics through {@code DataSetDTO.sources}; those topics are resolved in
 * {@code SourceConfDTO.dataSets} and kept only when their datasource has {@code dataSourceType = kafka}.
 * Disabled by default; run with
 * {@code mvn -pl yarina-task-executor-spark-dataset-app -Dyarina.kafka.it=true -Dtest=KafkaProcessorBodyIT test}.
 */
@EnabledIfSystemProperty(named = "yarina.kafka.it", matches = "true")
class KafkaProcessorBodyIT {

    private static final String KAFKA_CATALOG = "mykafka";
    private static final String ICEBERG_CATALOG = "yarinastorage";
    private static final String TIME_SOURCE = "orders_time_it";
    private static final String TIME_TARGET = "kafka_time_dds_it";
    private static final String CONTINUOUS_SOURCE = "orders_continuous_it";
    private static final String CONTINUOUS_TARGET = "kafka_continuous_dds_it";
    private static final String LIMIT_SOURCE = "orders_limit_it";
    private static final String LIMIT_TARGET = "kafka_limit_dds_it";
    private static final String FAILURE_SOURCE = "orders_failure_it";
    private static final String FAILURE_TARGET = "kafka_failure_dds_it";
    private static final String MULTI_SOURCE_A = "orders_multi_a_it";
    private static final String MULTI_SOURCE_B = "orders_multi_b_it";
    private static final String MULTI_TARGET = "kafka_multi_dds_it";
    private static final String LARGE_SOURCE = "orders_large_it";
    private static final String LARGE_TARGET = "kafka_large_dds_it";
    private static final String MERGE_KEY = "test.mergeDML";

    /** target -> Kafka topic sources declared by that target. */
    private static final Map<String, List<String>> TARGET_SOURCES = new LinkedHashMap<>();

    static {
        TARGET_SOURCES.put(TIME_TARGET, List.of(TIME_SOURCE));
        TARGET_SOURCES.put(CONTINUOUS_TARGET, List.of(CONTINUOUS_SOURCE));
        TARGET_SOURCES.put(LIMIT_TARGET, List.of(LIMIT_SOURCE));
        TARGET_SOURCES.put(FAILURE_TARGET, List.of(FAILURE_SOURCE));
        TARGET_SOURCES.put(MULTI_TARGET, List.of(MULTI_SOURCE_A, MULTI_SOURCE_B));
        TARGET_SOURCES.put(LARGE_TARGET, List.of(LARGE_SOURCE));
    }

    private static final KafkaContainer KAFKA =
            new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));
    private static SparkSession spark;
    private static ConfigRestClientApi config;
    private static SQLTemplateFactory templateFactory;
    /** Model script for the failure scenario, swapped by the test to trigger a MERGE error. */
    private static final AtomicReference<String> FAILURE_SCRIPT = new AtomicReference<>();

    @BeforeAll
    static void setUp() throws Exception {
        KAFKA.start();
        List<NewTopic> topics = new ArrayList<>();
        TARGET_SOURCES.values().stream().flatMap(List::stream).distinct()
                .forEach(source -> topics.add(new NewTopic(source, 1, (short) 1)));
        try (AdminClient admin = AdminClient.create(adminProperties())) {
            admin.createTopics(topics).all().get();
        }

        Path warehouse = Files.createTempDirectory("kafka-body-it-warehouse");
        spark = SparkSession.builder()
                .master("local[2]")
                .appName("KafkaProcessorBodyIT")
                .config("spark.ui.enabled", "false")
                .config("spark.sql.shuffle.partitions", "1")
                .config("spark.sql.catalog." + KAFKA_CATALOG, KafkaTableCatalog.class.getName())
                .config("spark.sql.catalog." + ICEBERG_CATALOG, "org.apache.iceberg.spark.SparkCatalog")
                .config("spark.sql.catalog." + ICEBERG_CATALOG + ".type", "hadoop")
                .config("spark.sql.catalog." + ICEBERG_CATALOG + ".warehouse", warehouse.toString())
                .getOrCreate();
        TARGET_SOURCES.keySet().forEach(target ->
                spark.sql("CREATE TABLE " + ICEBERG_CATALOG + ".default." + target + " (uid string, amount int)"));

        config = mock(ConfigRestClientApi.class);
        when(config.getGlobalVars()).thenReturn(Map.of());
        TARGET_SOURCES.values().stream().flatMap(List::stream).distinct()
                .forEach(source -> when(config.getDataSetDTO(source)).thenReturn(kafkaDataSet(source)));
        TARGET_SOURCES.forEach((target, sources) ->
                when(config.getDataSetDTO(target)).thenReturn(targetDataSet(target, sources)));
        when(config.getDataSourceDTO(KAFKA_CATALOG)).thenReturn(kafkaDataSource());
        when(config.getDataSourceDTO(ICEBERG_CATALOG)).thenReturn(icebergDataSource());
        when(config.getScript(MERGE_KEY)).thenReturn(mergeTemplate());

        for (Map.Entry<String, List<String>> entry : TARGET_SOURCES.entrySet()) {
            String target = entry.getKey();
            List<String> sources = entry.getValue();
            if (FAILURE_TARGET.equals(target)) {
                FAILURE_SCRIPT.set(modelFor(sources));
                when(config.getDataSetModelScript(target)).thenAnswer(inv -> FAILURE_SCRIPT.get());
            } else {
                when(config.getDataSetModelScript(target)).thenReturn(modelFor(sources));
            }
            SourceConfDTO sourceConf = new SourceConfDTO();
            sourceConf.setTargetDataSetKeyName(target);
            sourceConf.getDataSets().put(target, targetDataSet(target, sources));
            for (String source : sources) {
                sourceConf.getDataSets().put(source, kafkaDataSet(source));
            }
            sourceConf.getDataSources().put(KAFKA_CATALOG, kafkaDataSource());
            sourceConf.getDataSources().put(ICEBERG_CATALOG, icebergDataSource());
            when(config.getSourceConfDTO(target)).thenReturn(sourceConf);
        }
        KafkaCatalogConfig.setConfigRestClientApi(config);

        templateFactory = new SQLTemplateFactory(new DtoMergeUtils(new ObjectMapper()), config);
    }

    @AfterAll
    static void tearDown() {
        if (spark != null) {
            spark.stop();
        }
        KafkaCatalogConfig.clearConfigRestClientApi();
        KAFKA.stop();
    }

    @Test
    void timeBasedFiltersByBrokerTimestampAndIsIdempotent() throws Exception {
        // Kafka expires old segments, and offsetsForTimes assumes timestamps grow within a partition,
        // so use recent timestamps and send the records in chronological order.
        OffsetDateTime end = recentUtc();
        OffsetDateTime start = end.minusHours(2);
        produce(TIME_SOURCE, List.of(
                record(TIME_SOURCE, "inside-1", start.plusMinutes(30)),
                record(TIME_SOURCE, "inside-2", start.plusHours(1)),
                record(TIME_SOURCE, "at-end", end),
                record(TIME_SOURCE, "outside", end.plusMinutes(30))));

        ScheduledTaskDTO task = task(TIME_TARGET, Map.of());
        task.setIntervalStartDateTime(start.format(org.yarina.client.api.utils.DateTimeUtils.dateTimeFormatWithTZ));
        task.setIntervalEndDateTime(end.format(org.yarina.client.api.utils.DateTimeUtils.dateTimeFormatWithTZ));

        TimeBasedKafkaSparkTaskProcessorBody body = new TimeBasedKafkaSparkTaskProcessorBody(
                config, spark, new SparkDataSourceManipulatorFactory(spark), templateFactory);
        body.run(task);
        assertEquals(2, targetRows(TIME_TARGET));

        // Same interval again: MERGE is idempotent on uid.
        body.run(task);
        assertEquals(2, targetRows(TIME_TARGET));
    }

    @Test
    void timeBasedReadsEveryKafkaSourceDeclaredByTarget() throws Exception {
        OffsetDateTime start = recentUtc();
        OffsetDateTime end = start.plusDays(1);
        produce(MULTI_SOURCE_A, List.of(record(MULTI_SOURCE_A, "m1", start.plusHours(1))));
        produce(MULTI_SOURCE_B, List.of(record(MULTI_SOURCE_B, "m2", start.plusHours(2))));

        ScheduledTaskDTO task = task(MULTI_TARGET, Map.of());
        task.setIntervalStartDateTime(start.format(org.yarina.client.api.utils.DateTimeUtils.dateTimeFormatWithTZ));
        task.setIntervalEndDateTime(end.format(org.yarina.client.api.utils.DateTimeUtils.dateTimeFormatWithTZ));

        TimeBasedKafkaSparkTaskProcessorBody body = new TimeBasedKafkaSparkTaskProcessorBody(
                config, spark, new SparkDataSourceManipulatorFactory(spark), templateFactory);
        body.run(task);
        assertEquals(2, targetRows(MULTI_TARGET));

        // Same interval again: both topics are re-read, but the MERGE stays idempotent.
        body.run(task);
        assertEquals(2, targetRows(MULTI_TARGET));
    }

    @Test
    void timeBasedLargeTopicReadsOnlyTheBrokerTimeSegment() throws Exception {
        // One message per millisecond; a 1000 ms interval must ingest only 1000 of 100000 messages.
        // A recent base keeps Kafka from expiring the records by their timestamp.
        long baseMs = System.currentTimeMillis() - 60 * 60 * 1000L;
        List<ProducerRecord<String, String>> records = new ArrayList<>();
        for (int i = 0; i < 100_000; i++) {
            records.add(record(LARGE_SOURCE, "large-" + i, baseMs + i));
        }
        produce(LARGE_SOURCE, records);

        OffsetDateTime start = OffsetDateTime.ofInstant(Instant.ofEpochMilli(baseMs), ZoneOffset.UTC);
        OffsetDateTime end = start.plusNanos(1000L * 1_000_000L);
        ScheduledTaskDTO task = task(LARGE_TARGET, Map.of());
        task.setIntervalStartDateTime(start.format(org.yarina.client.api.utils.DateTimeUtils.dateTimeFormatWithTZ));
        task.setIntervalEndDateTime(end.format(org.yarina.client.api.utils.DateTimeUtils.dateTimeFormatWithTZ));

        TimeBasedKafkaSparkTaskProcessorBody body = new TimeBasedKafkaSparkTaskProcessorBody(
                config, spark, new SparkDataSourceManipulatorFactory(spark), templateFactory);
        body.run(task);
        assertEquals(1000, targetRows(LARGE_TARGET));
    }

    @Test
    void continuousStopsAfterMaxIterationsAndCheckpointPreventsReplay() throws Exception {
        // Exactly maxOffsetsPerTrigger records: after the first run there is nothing new to consume,
        // so a re-run with the same checkpoint must not change the target.
        String checkpoint = Files.createTempDirectory("kafka-body-it-checkpoint").toString();
        produce(CONTINUOUS_SOURCE, List.of(
                record(CONTINUOUS_SOURCE, "c1", System.currentTimeMillis()),
                record(CONTINUOUS_SOURCE, "c2", System.currentTimeMillis()),
                record(CONTINUOUS_SOURCE, "c3", System.currentTimeMillis())));

        ScheduledTaskDTO task = task(CONTINUOUS_TARGET, Map.of(
                ContinuousKafkaSparkTaskProcessorBody.ARG_MAX_ITERATIONS, "1",
                ContinuousKafkaSparkTaskProcessorBody.ARG_MAX_OFFSETS_PER_TRIGGER, "3",
                ContinuousKafkaSparkTaskProcessorBody.ARG_CHECKPOINT_LOCATION, checkpoint,
                ContinuousKafkaSparkTaskProcessorBody.ARG_TRIGGER_INTERVAL, "1 second",
                "watchdogTimeoutMs", "20000"));

        ContinuousKafkaSparkTaskProcessorBody body = continuousCounterpart();
        body.run(task);
        assertEquals(3, targetRows(CONTINUOUS_TARGET));

        // Re-run with the same checkpoint: no new data is read, so the target stays unchanged.
        body.run(task);
        assertEquals(3, targetRows(CONTINUOUS_TARGET));
    }

    @Test
    void maxOffsetsPerTriggerLimitsRowsInOneBatch() throws Exception {
        String checkpoint = Files.createTempDirectory("kafka-body-it-limit-checkpoint").toString();
        List<ProducerRecord<String, String>> records = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            records.add(record(LIMIT_SOURCE, "l" + i, System.currentTimeMillis()));
        }
        produce(LIMIT_SOURCE, records);

        ScheduledTaskDTO task = task(LIMIT_TARGET, Map.of(
                ContinuousKafkaSparkTaskProcessorBody.ARG_MAX_ITERATIONS, "1",
                ContinuousKafkaSparkTaskProcessorBody.ARG_MAX_OFFSETS_PER_TRIGGER, "3",
                ContinuousKafkaSparkTaskProcessorBody.ARG_CHECKPOINT_LOCATION, checkpoint,
                ContinuousKafkaSparkTaskProcessorBody.ARG_TRIGGER_INTERVAL, "1 second",
                "watchdogTimeoutMs", "20000"));

        continuousCounterpart().run(task);
        // Six messages are available, but a single micro-batch is capped at three.
        assertEquals(3, targetRows(LIMIT_TARGET));
    }

    @Test
    void mergeFailureDoesNotAdvanceCheckpointAndReplayStaysIdempotent() throws Exception {
        String checkpoint = Files.createTempDirectory("kafka-body-it-failure-checkpoint").toString();
        produce(FAILURE_SOURCE, List.of(
                record(FAILURE_SOURCE, "f1", System.currentTimeMillis()),
                record(FAILURE_SOURCE, "f2", System.currentTimeMillis()),
                record(FAILURE_SOURCE, "f3", System.currentTimeMillis())));

        ScheduledTaskDTO task = task(FAILURE_TARGET, Map.of(
                ContinuousKafkaSparkTaskProcessorBody.ARG_MAX_ITERATIONS, "1",
                ContinuousKafkaSparkTaskProcessorBody.ARG_MAX_OFFSETS_PER_TRIGGER, "3",
                ContinuousKafkaSparkTaskProcessorBody.ARG_CHECKPOINT_LOCATION, checkpoint,
                ContinuousKafkaSparkTaskProcessorBody.ARG_TRIGGER_INTERVAL, "1 second",
                "watchdogTimeoutMs", "20000"));
        ContinuousKafkaSparkTaskProcessorBody body = continuousCounterpart();

        // The MERGE references a column that does not exist in the batch view -> analysis error.
        FAILURE_SCRIPT.set("SELECT uid, amount, no_such_column FROM {{ refCat('" + FAILURE_SOURCE + "') }}");
        assertThrows(TaskFailedException.class, () -> body.run(task));
        assertEquals(0, targetRows(FAILURE_TARGET), "failed MERGE must not write to the target");

        // A successful re-run on the SAME checkpoint must see the same (uncommitted) offsets.
        FAILURE_SCRIPT.set(validModel(FAILURE_SOURCE));
        body.run(task);
        assertEquals(3, targetRows(FAILURE_TARGET), "checkpoint advanced despite failed MERGE");

        // A further successful re-run must not duplicate rows even if the batch were replayed.
        body.run(task);
        assertEquals(3, targetRows(FAILURE_TARGET));
    }

    private ContinuousKafkaSparkTaskProcessorBody continuousCounterpart() {
        return new ContinuousKafkaSparkTaskProcessorBody(
                config, spark, new SparkDataSourceManipulatorFactory(spark), templateFactory);
    }

    private static String modelFor(List<String> sources) {
        if (sources.size() == 1) {
            return validModel(sources.get(0));
        }
        return sources.stream()
                .map(source -> "SELECT uid, amount FROM {{ refCat('" + source + "') }}")
                .collect(Collectors.joining(" UNION ALL "));
    }

    private static String validModel(String source) {
        return "SELECT uid, amount FROM {{ refCat('" + source + "') }}";
    }

    private ScheduledTaskDTO task(String target, Map<String, String> args) {
        SQLTemplateDTO sqlTemplate = new SQLTemplateDTO();
        sqlTemplate.setMergeDML(MERGE_KEY);
        ScheduledTaskDTO task = new ScheduledTaskDTO();
        task.setName("kafka-body-it");
        task.setDataSetKeyName(target);
        task.setSqlTemplate(sqlTemplate);
        task.setTaskProcessorArgs(new HashMap<>(args));
        return task;
    }

    /** A base timestamp recent enough to survive Kafka's log retention. */
    private static OffsetDateTime recentUtc() {
        return OffsetDateTime.ofInstant(Instant.ofEpochMilli(System.currentTimeMillis() - 60 * 60 * 1000L),
                ZoneOffset.UTC);
    }

    private long targetRows(String target) {
        return spark.sql("SELECT * FROM " + ICEBERG_CATALOG + ".default." + target).count();
    }

    private void produce(String topic, List<ProducerRecord<String, String>> records) {
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(producerProperties())) {
            records.forEach(producer::send);
            producer.flush();
        }
    }

    private ProducerRecord<String, String> record(String topic, String uid, Object when) {
        long timestamp = when instanceof OffsetDateTime odt
                ? odt.toInstant().toEpochMilli()
                : (Long) when;
        return new ProducerRecord<>(topic, null, timestamp, uid,
                "{\"uid\":\"" + uid + "\",\"amount\":1}");
    }

    private static Properties producerProperties() {
        Properties properties = new Properties();
        properties.put("bootstrap.servers", KAFKA.getBootstrapServers());
        properties.put("key.serializer", org.apache.kafka.common.serialization.StringSerializer.class.getName());
        properties.put("value.serializer", org.apache.kafka.common.serialization.StringSerializer.class.getName());
        return properties;
    }

    private static Properties adminProperties() {
        Properties properties = new Properties();
        properties.put("bootstrap.servers", KAFKA.getBootstrapServers());
        return properties;
    }

    private static DataSetDTO kafkaDataSet(String source) {
        ColumnDTO uid = column("uid", "string", 0);
        ColumnDTO amount = column("amount", "integer", 1);
        DataSetDTO dataSet = new DataSetDTO();
        dataSet.setKeyName(source);
        dataSet.setDataSourceKeyName(KAFKA_CATALOG);
        dataSet.setTableName(source);
        dataSet.setDatabaseSchemaName("");
        dataSet.setColumnSchema(List.of(uid, amount));
        dataSet.setProperties(Map.of("key.column", "uid"));
        return dataSet;
    }

    private static DataSetDTO targetDataSet(String target, List<String> sources) {
        ColumnDTO uid = column("uid", "string", 0);
        ColumnDTO amount = column("amount", "integer", 1);
        DataSetConstraintDTO primary = new DataSetConstraintDTO();
        primary.setType(Types.ConstraintType.PRIMARY);
        primary.setColumns("uid");
        DataSetDTO dataSet = new DataSetDTO();
        dataSet.setKeyName(target);
        dataSet.setDataSourceKeyName(ICEBERG_CATALOG);
        dataSet.setDatabaseSchemaName("default");
        dataSet.setTableName(target);
        dataSet.setColumnSchema(List.of(uid, amount));
        dataSet.setConstraints(Map.of("primary", primary));
        for (String source : sources) {
            dataSet.getSources().put(source, new DataSetSourceDTO());
        }
        return dataSet;
    }

    private static ColumnDTO column(String name, String type, int order) {
        ColumnDTO column = new ColumnDTO();
        column.setName(name);
        column.setDataType(type);
        column.setOrder(order);
        return column;
    }

    private static String mergeTemplate() {
        return "{% set targetDataSet = dataSets[targetDataSetKeyName] %}"
                + "MERGE INTO {{ refCat(targetDataSetKeyName) }} t "
                + "USING ({{ script }}) q ON ({{ extractMergeOn(targetDataSet,'t','q') }}) "
                + "WHEN MATCHED THEN UPDATE SET t.amount = q.amount "
                + "WHEN NOT MATCHED BY TARGET THEN INSERT "
                + "({{ extractColumnsCS(targetDataSet) }}) "
                + "VALUES ({{ extractMergeInsertValues(targetDataSet,'q') }})";
    }

    private static DataSourceDTO kafkaDataSource() {
        String bootstrap = KAFKA.getBootstrapServers();
        ServiceDTO service = new ServiceDTO();
        service.setHost(bootstrap.substring(0, bootstrap.lastIndexOf(':')));
        service.setPort(bootstrap.substring(bootstrap.lastIndexOf(':') + 1));
        DataSourceDTO dataSource = new DataSourceDTO();
        dataSource.setKeyName(KAFKA_CATALOG);
        dataSource.setDataSourceType(Types.DataSourceType.KAFKA);
        dataSource.setService(service);
        return dataSource;
    }

    private static DataSourceDTO icebergDataSource() {
        DataSourceDTO dataSource = new DataSourceDTO();
        dataSource.setKeyName(ICEBERG_CATALOG);
        dataSource.setDataSourceType(Types.DataSourceType.ICEBERG);
        return dataSource;
    }
}
