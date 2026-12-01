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
package org.yarina.spark.kafka.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.DataFrameReader;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.RowFactory;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.streaming.StreamingQuery;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.Metadata;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.utility.DockerImageName;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.configs.datasource.ServiceDTO;
import org.yarina.client.api.dto.configs.dataset.ColumnDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;
import org.yarina.client.rest.config.ConfigRestClientApi;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * End-to-end tests with a real Kafka broker and a local Spark session.
 *
 * <p>Disabled by default (Testcontainers + Spark are expensive). Run with:
 * <pre>{@code mvn -pl yarina-spark-kafka-catalog -Dyarina.kafka.it=true -Dtest=KafkaCatalogIT test}</pre>
 */
@EnabledIfSystemProperty(named = "yarina.kafka.it", matches = "true")
class KafkaCatalogIT {

    private static final String SOURCE_TOPIC = "orders";
    private static final String SINK_TOPIC = "orders_copy";
    private static final String INSERT_TOPIC = "orders_insert";
    private static final String TIME_TOPIC = "orders_time";
    private static final String TIME_MULTI_TOPIC = "orders_time_multi";
    private static final String TIME_LARGE_TOPIC = "orders_time_large";
    // Use a recent timestamp: Kafka deletes segments whose max timestamp is older than retention.ms.
    private static final long TIME_BASE_MS = System.currentTimeMillis() - 60 * 60 * 1000L;
    private static final long MINUTE_MS = 60_000L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Container
    private static final KafkaContainer KAFKA =
            new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));

    private static SparkSession spark;
    private static String bootstrapServers;

    @BeforeAll
    static void setUp() throws Exception {
        KAFKA.start();
        bootstrapServers = KAFKA.getBootstrapServers();

        try (AdminClient admin = AdminClient.create(adminProperties())) {
            admin.createTopics(List.of(
                    new NewTopic(SOURCE_TOPIC, 2, (short) 1),
                    new NewTopic(SINK_TOPIC, 2, (short) 1),
                    new NewTopic(INSERT_TOPIC, 2, (short) 1),
                    new NewTopic(TIME_TOPIC, 1, (short) 1),
                    new NewTopic(TIME_MULTI_TOPIC, 2, (short) 1),
                    new NewTopic(TIME_LARGE_TOPIC, 1, (short) 1)));
        }

        ConfigRestClientApi client = mock(ConfigRestClientApi.class);
        when(client.getDataSetDTO(SOURCE_TOPIC)).thenReturn(dataSet(SOURCE_TOPIC));
        DataSetDTO alias = dataSet("orders_alias");
        alias.setTableName(SOURCE_TOPIC);
        when(client.getDataSetDTO("orders_alias")).thenReturn(alias);
        when(client.getDataSetDTO(SINK_TOPIC)).thenReturn(dataSet(SINK_TOPIC));
        when(client.getDataSetDTO(INSERT_TOPIC)).thenReturn(dataSet(INSERT_TOPIC));
        when(client.getDataSetDTO(TIME_TOPIC)).thenReturn(dataSet(TIME_TOPIC));
        when(client.getDataSetDTO(TIME_MULTI_TOPIC)).thenReturn(dataSet(TIME_MULTI_TOPIC));
        when(client.getDataSetDTO(TIME_LARGE_TOPIC)).thenReturn(dataSet(TIME_LARGE_TOPIC));
        when(client.getDataSourceDTO("kafka_src")).thenReturn(dataSource());
        KafkaCatalogConfig.setConfigRestClientApi(client);

        spark = SparkSession.builder()
                .master("local[2]")
                .appName("KafkaCatalogIT")
                .config("spark.ui.enabled", "false")
                .config("spark.sql.shuffle.partitions", "2")
                .config("spark.sql.catalog.mykafka", KafkaTableCatalog.class.getName())
                .config("spark.sql.catalog.mykafka.table.cache.ttl.ms", "600000")
                .getOrCreate();

        try (KafkaProducer<String, String> producer = new KafkaProducer<>(producerProperties())) {
            for (int i = 0; i < 6; i++) {
                producer.send(new ProducerRecord<>(SOURCE_TOPIC, "user-" + i,
                        "{\"uid\":\"user-" + i + "\",\"amount\":" + i + "}"));
            }
            // Five records with distinct explicit broker timestamps: t0..t4.
            for (int i = 0; i < 5; i++) {
                producer.send(new ProducerRecord<>(TIME_TOPIC, null, TIME_BASE_MS + i * MINUTE_MS,
                        "t" + i, timeRecord("t" + i, i)));
            }
            // Two partitions with overlapping but different time ranges.
            for (int i = 0; i < 3; i++) {
                producer.send(new ProducerRecord<>(TIME_MULTI_TOPIC, 0, TIME_BASE_MS + i * MINUTE_MS,
                        "p0-t" + i, timeRecord("p0-t" + i, i)));
                producer.send(new ProducerRecord<>(TIME_MULTI_TOPIC, 1,
                        TIME_BASE_MS + (i + 2) * MINUTE_MS, "p1-t" + (i + 2),
                        timeRecord("p1-t" + (i + 2), i + 2)));
            }
            // One message per millisecond: a 1000 ms interval must read only 1000 of 100000.
            for (int i = 0; i < 100_000; i++) {
                producer.send(new ProducerRecord<>(TIME_LARGE_TOPIC, null, TIME_BASE_MS + i,
                        "large-" + i, timeRecord("large-" + i, i)));
            }
            producer.flush();
        }
    }

    @AfterAll
    static void tearDown() {
        if (spark != null) {
            spark.stop();
        }
        KafkaProducerFactory.closeAll();
        KafkaCatalogConfig.clearConfigRestClientApi();
        KAFKA.stop();
    }

    @Test
    void readStreamUsesSchemaFromDataSet() throws Exception {
        Dataset<Row> source = spark.readStream()
                .option("startingOffsets", "earliest")
                .table("mykafka." + SOURCE_TOPIC);

        assertEquals("uid", source.schema().fields()[0].name());
        assertEquals(DataTypes.IntegerType, source.schema().fields()[1].dataType());

        Path checkpoint = Files.createTempDirectory("kafka-catalog-it-read");
        StreamingQuery query = source.writeStream()
                .format("memory")
                .queryName("kafka_source_sink")
                .outputMode("append")
                .option("checkpointLocation", checkpoint.toString())
                .start();
        try {
            long deadline = System.currentTimeMillis() + 30_000;
            while (spark.sql("SELECT * FROM kafka_source_sink").count() < 6
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(250);
            }
            assertEquals(6, spark.sql("SELECT * FROM kafka_source_sink").count());
            Row streamed = spark.sql("SELECT `timestamp`, `offset`, `valueSize` "
                    + "FROM kafka_source_sink LIMIT 1").first();
            assertNotNull(streamed.get(0), "broker timestamp must be present on streamed rows");
            assertEquals(5, source.schema().fields().length); // 2 payload + 3 synthetic columns
        } finally {
            query.stop();
        }
    }

    @Test
    void batchTimestampOptionsSelectHalfOpenSegment() {
        Dataset<Row> batch = batchRead(TIME_TOPIC, atMinute(1), atMinute(3));
        assertEquals(2, batch.count());
        assertEquals(Set.of("t1", "t2"), uids(batch));
    }

    @Test
    void startingTimestampInFutureReturnsNoRows() {
        assertEquals(0, batchRead(TIME_TOPIC, atMinute(9), null).count());
        assertEquals(0, batchRead(TIME_TOPIC, atMinute(9), atMinute(10)).count());
    }

    @Test
    void endingTimestampBeyondLatestIncludesAllFromStart() {
        Dataset<Row> batch = batchRead(TIME_TOPIC, atMinute(1), atMinute(9));
        assertEquals(4, batch.count());
        assertEquals(Set.of("t1", "t2", "t3", "t4"), uids(batch));
    }

    @Test
    void partitionsWithoutMessagesAfterStartAreSkipped() {
        // Partition 0 ends at t2, so only partition 1 has data in [t3, t9).
        Dataset<Row> batch = batchRead(TIME_MULTI_TOPIC, atMinute(3), atMinute(9));
        assertEquals(2, batch.count());
        assertEquals(Set.of("p1-t3", "p1-t4"), uids(batch));
        assertEquals(0, batchRead(TIME_MULTI_TOPIC, atMinute(9), atMinute(10)).count());
    }

    @Test
    void equalTimestampsProduceEmptySegment() {
        assertEquals(0, batchRead(TIME_TOPIC, atMinute(1), atMinute(1)).count());
    }

    @Test
    void explicitOffsetBoundConflictsWithTimestampBound() {
        Exception error = assertThrows(Exception.class, () -> spark.read()
                .option(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, atMinute(1))
                .option(KafkaOptionsResolver.OPT_STARTING_OFFSETS, "3")
                .table("mykafka." + TIME_TOPIC).count());
        assertTrue(hasCause(error, IllegalArgumentException.class), error.getMessage());
    }

    @Test
    void readStreamRejectsTimestampOptions() throws Exception {
        Dataset<Row> source = spark.readStream()
                .option(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, atMinute(1))
                .table("mykafka." + TIME_TOPIC);
        Path checkpoint = Files.createTempDirectory("kafka-catalog-it-time-stream");
        StreamingQuery query = source.writeStream()
                .format("memory")
                .queryName("kafka_time_stream_rejected")
                .outputMode("append")
                .option("checkpointLocation", checkpoint.toString())
                .start();
        try {
            Exception error = assertThrows(Exception.class, query::awaitTermination);
            assertTrue(hasCause(error, UnsupportedOperationException.class), error.getMessage());
        } finally {
            query.stop();
        }
    }

    @Test
    void startingTimestampAloneReadsToLatest() {
        Dataset<Row> batch = batchRead(TIME_TOPIC, atMinute(1), null);
        assertEquals(4, batch.count());
        assertEquals(Set.of("t1", "t2", "t3", "t4"), uids(batch));
    }

    @Test
    void endingTimestampAloneReadsFromEarliest() {
        Dataset<Row> batch = batchRead(TIME_TOPIC, null, atMinute(3));
        assertEquals(3, batch.count());
        assertEquals(Set.of("t0", "t1", "t2"), uids(batch));
    }

    @Test
    void multiplePartitionsUseTheirOwnSegments() {
        Dataset<Row> batch = batchRead(TIME_MULTI_TOPIC, atMinute(1), atMinute(3));
        // p0: t1,t2 ; p1: t2 (t3 and t4 are excluded).
        assertEquals(3, batch.count());
        assertEquals(Set.of("p0-t1", "p0-t2", "p1-t2"), uids(batch));
    }

    @Test
    void largeTopicReadsOnlyTheRequestedTimeSegment() {
        long count = batchRead(TIME_LARGE_TOPIC, iso(TIME_BASE_MS), iso(TIME_BASE_MS + 1000)).count();
        assertEquals(1000, count);
        assertEquals(100_000, spark.read().table("mykafka." + TIME_LARGE_TOPIC).count());
    }

    @Test
    void datasetKeyNameIsTableAndTableNameIsPhysicalTopic() {
        Dataset<Row> batch = spark.read().table("mykafka.orders_alias");
        assertEquals(6, batch.count());
        assertEquals(Set.of("user-0", "user-1", "user-2", "user-3", "user-4", "user-5"), uids(batch));
    }

    @Test
    void writeToTopicSendsKeyAndValue() throws Exception {
        StructType schema = new StructType(new StructField[]{
                new StructField("uid", DataTypes.StringType, false, Metadata.empty()),
                new StructField("amount", DataTypes.IntegerType, false, Metadata.empty())
        });
        Dataset<Row> rows = spark.createDataFrame(
                List.of(RowFactory.create("writer-1", 100), RowFactory.create("writer-2", 200)), schema);

        rows.writeTo("mykafka." + SINK_TOPIC)
                .option("key.column", "uid")
                .append();

        List<ConsumerRecord<String, String>> records = consume(SINK_TOPIC, 2);
        assertEquals(2, records.size());
        assertTrue(records.stream().anyMatch(record -> "writer-1".equals(record.key())
                && record.value().contains("\"amount\":100")));
    }

    @Test
    void insertIntoAnotherKafkaTopic() throws Exception {
        spark.sql("INSERT INTO mykafka." + INSERT_TOPIC
                + " SELECT uid, amount FROM mykafka." + SOURCE_TOPIC);

        List<ConsumerRecord<String, String>> records = consume(INSERT_TOPIC, 6);
        assertEquals(6, records.size());
        assertTrue(records.stream().anyMatch(record -> "user-5".equals(record.key())));
        for (ConsumerRecord<String, String> record : records) {
            JsonNode json = MAPPER.readTree(record.value());
            assertFalse(json.has(KafkaTableSchema.COLUMN_TIMESTAMP));
            assertFalse(json.has(KafkaTableSchema.COLUMN_OFFSET));
            assertFalse(json.has(KafkaTableSchema.COLUMN_VALUE_SIZE));
        }
    }

    private static List<ConsumerRecord<String, String>> consume(String topic, int expected) {
        List<ConsumerRecord<String, String>> result = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerProperties())) {
            consumer.subscribe(List.of(topic));
            long deadline = System.currentTimeMillis() + 30_000;
            while (result.size() < expected && System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                records.forEach(result::add);
            }
            return result;
        }
    }

    private static Properties producerProperties() {
        Properties properties = new Properties();
        properties.put("bootstrap.servers", bootstrapServers);
        properties.put("key.serializer", StringSerializer.class.getName());
        properties.put("value.serializer", StringSerializer.class.getName());
        return properties;
    }

    private static Map<String, Object> consumerProperties() {
        Map<String, Object> properties = new HashMap<>();
        properties.put("bootstrap.servers", bootstrapServers);
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, "kafka-catalog-it");
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        return properties;
    }

    private static Map<String, Object> adminProperties() {
        Map<String, Object> properties = new HashMap<>(consumerProperties());
        properties.remove(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG);
        properties.remove(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG);
        return properties;
    }

    private static Dataset<Row> batchRead(String topic, String startingTimestamp, String endingTimestamp) {
        DataFrameReader reader = spark.read();
        if (startingTimestamp != null) {
            reader = reader.option(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, startingTimestamp);
        }
        if (endingTimestamp != null) {
            reader = reader.option(KafkaOptionsResolver.OPT_ENDING_TIMESTAMP, endingTimestamp);
        }
        return reader.table("mykafka." + topic);
    }

    private static String atMinute(int minute) {
        return iso(TIME_BASE_MS + minute * MINUTE_MS);
    }

    private static String iso(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis).toString();
    }

    private static Set<String> uids(Dataset<Row> batch) {
        return batch.select("uid").collectAsList().stream()
                .map(row -> row.getString(0)).collect(Collectors.toSet());
    }

    private static String timeRecord(String uid, int amount) {
        return "{\"uid\":\"" + uid + "\",\"amount\":" + amount + "}";
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return true;
            }
        }
        return false;
    }

    private static DataSourceDTO dataSource() {
        ServiceDTO service = new ServiceDTO();
        service.setHost(bootstrapServers.substring(0, bootstrapServers.lastIndexOf(':')));
        service.setPort(bootstrapServers.substring(bootstrapServers.lastIndexOf(':') + 1));
        DataSourceDTO dataSource = new DataSourceDTO();
        dataSource.setKeyName("kafka_src");
        dataSource.setDataSourceType(org.yarina.client.api.constant.Types.DataSourceType.KAFKA);
        dataSource.setService(service);
        return dataSource;
    }

    private static DataSetDTO dataSet(String topic) {
        ColumnDTO uid = new ColumnDTO();
        uid.setName("uid");
        uid.setDataType("string");
        uid.setOrder(0);
        ColumnDTO amount = new ColumnDTO();
        amount.setName("amount");
        amount.setDataType("integer");
        amount.setOrder(1);

        DataSetDTO dataSet = new DataSetDTO();
        dataSet.setKeyName(topic);
        dataSet.setDataSourceKeyName("kafka_src");
        dataSet.setColumnSchema(List.of(uid, amount));
        dataSet.setProperties(Map.of("key.column", "uid"));
        return dataSet;
    }
}
