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
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.spark.sql.SparkSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;
import org.yarina.client.api.dto.common.SQLTemplateDTO;
import org.yarina.client.api.dto.configs.dataset.ColumnDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.configs.datasource.ServiceDTO;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskDTO;
import org.yarina.client.api.dto.task.SourceConfDTO;
import org.yarina.client.api.utils.DtoMergeUtils;
import org.yarina.client.rest.config.ConfigRestClientApi;
import org.yarina.spark.kafka.catalog.KafkaCatalogConfig;
import org.yarina.spark.kafka.catalog.KafkaTableCatalog;
import org.yarina.taskexecutor.api.factory.SQLTemplateFactory;
import org.yarina.taskexecutor.api.processor.body.sql.AppendSQLProcessorBody;
import org.yarina.taskexecutor.spark.dataset.datasourcemanipulator.SparkDataSourceManipulatorFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Guarded integration test: a regular {@link AppendSQLProcessorBody} writes to a Kafka topic through
 * the catalog with a plain {@code INSERT INTO mykafka.<topic> ...} statement. No body changes are
 * required: {@code executeUtils} executes arbitrary SQL.
 *
 * <p>Run with {@code -Dyarina.kafka.it=true}.
 */
@EnabledIfSystemProperty(named = "yarina.kafka.it", matches = "true")
class KafkaSQLProcessorWriteIT {

    private static final String TOPIC = "orders_append";
    private static final String CATALOG = "mykafka";

    private static final KafkaContainer KAFKA =
            new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));
    private static SparkSession spark;

    @BeforeAll
    static void setUp() throws Exception {
        KAFKA.start();
        try (AdminClient admin = AdminClient.create(adminProperties())) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get();
        }

        String bootstrap = KAFKA.getBootstrapServers();
        ConfigRestClientApi config = mock(ConfigRestClientApi.class);
        when(config.getDataSetDTO(TOPIC)).thenReturn(topicDataSet(bootstrap));
        when(config.getDataSourceDTO(CATALOG)).thenReturn(dataSource(bootstrap));
        KafkaCatalogConfig.setConfigRestClientApi(config);

        spark = SparkSession.builder()
                .master("local[2]")
                .appName("KafkaSQLProcessorWriteIT")
                .config("spark.ui.enabled", "false")
                .config("spark.sql.shuffle.partitions", "1")
                .config("spark.sql.catalog." + CATALOG, KafkaTableCatalog.class.getName())
                .getOrCreate();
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
    void appendProcessorInsertsIntoKafkaTopic() throws Exception {
        spark.sql("SELECT 'writer-1' AS uid, 100 AS amount").createOrReplaceTempView("append_source");

        String insertKey = "test.insertDML";
        String insertTemplate = "{% set targetDataSet = dataSets[targetDataSetKeyName] %}"
                + "INSERT INTO {{ refCat(targetDataSetKeyName) }} "
                + "({{ extractColumnsCS(targetDataSet) }}) "
                + "SELECT {{ extractColumnsCS(targetDataSet) }} FROM ({{ script }})";

        ConfigRestClientApi config = mock(ConfigRestClientApi.class);
        when(config.getGlobalVars()).thenReturn(Map.of());
        when(config.getDataSetDTO(TOPIC)).thenReturn(topicDataSet(KAFKA.getBootstrapServers()));
        when(config.getDataSourceDTO(CATALOG)).thenReturn(processorDataSource(KAFKA.getBootstrapServers()));
        when(config.getScript(insertKey)).thenReturn(insertTemplate);
        when(config.getDataSetModelScript(TOPIC)).thenReturn("SELECT uid, amount FROM append_source");
        SourceConfDTO sourceConf = new SourceConfDTO();
        sourceConf.setTargetDataSetKeyName(TOPIC);
        sourceConf.getDataSets().put(TOPIC, topicDataSet(KAFKA.getBootstrapServers()));
        sourceConf.getDataSources().put(CATALOG, processorDataSource(KAFKA.getBootstrapServers()));
        when(config.getSourceConfDTO(TOPIC)).thenReturn(sourceConf);
        // The catalog instance created by Spark still uses the client injected in setUp().

        SQLTemplateDTO sqlTemplate = new SQLTemplateDTO();
        sqlTemplate.setInsertDML(insertKey);
        ScheduledTaskDTO task = new ScheduledTaskDTO();
        task.setName("append-to-kafka");
        task.setDataSetKeyName(TOPIC);
        task.setSqlTemplate(sqlTemplate);

        SQLTemplateFactory templateFactory = new SQLTemplateFactory(
                new DtoMergeUtils(new ObjectMapper()), config);
        AppendSQLProcessorBody body = new AppendSQLProcessorBody(
                config, new SparkDataSourceManipulatorFactory(spark), templateFactory);
        body.run(task);

        List<ConsumerRecord<String, String>> records = consume(1);
        assertEquals(1, records.size());
        assertEquals("writer-1", records.get(0).key());
        assertTrue(records.get(0).value().contains("\"amount\":100"));
        assertTrue(!records.get(0).value().contains("timestamp"));
    }

    private static List<ConsumerRecord<String, String>> consume(int expected) {
        List<ConsumerRecord<String, String>> result = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerProperties())) {
            consumer.subscribe(List.of(TOPIC));
            long deadline = System.currentTimeMillis() + 30_000;
            while (result.size() < expected && System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                records.forEach(result::add);
            }
            return result;
        }
    }

    private static Properties consumerProperties() {
        Properties properties = new Properties();
        properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, "kafka-sql-write-it");
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        return properties;
    }

    private static Properties adminProperties() {
        Properties properties = consumerProperties();
        properties.remove(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG);
        properties.remove(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG);
        return properties;
    }

    private static DataSetDTO topicDataSet(String bootstrap) {
        ColumnDTO uid = new ColumnDTO();
        uid.setName("uid");
        uid.setDataType("string");
        uid.setOrder(0);
        ColumnDTO amount = new ColumnDTO();
        amount.setName("amount");
        amount.setDataType("integer");
        amount.setOrder(1);

        DataSetDTO dataSet = new DataSetDTO();
        dataSet.setKeyName(TOPIC);
        dataSet.setDataSourceKeyName(CATALOG);
        dataSet.setDatabaseSchemaName("default");
        dataSet.setTableName(TOPIC);
        dataSet.setColumnSchema(List.of(uid, amount));
        dataSet.setProperties(Map.of("key.column", "uid"));
        return dataSet;
    }

    /** Catalog data source: dataSourceType=kafka identifies the catalog registered as spark.sql.catalog.mykafka. */
    private static DataSourceDTO dataSource(String bootstrap) {
        ServiceDTO service = new ServiceDTO();
        service.setHost(bootstrap.substring(0, bootstrap.lastIndexOf(':')));
        service.setPort(bootstrap.substring(bootstrap.lastIndexOf(':') + 1));
        DataSourceDTO dataSource = new DataSourceDTO();
        dataSource.setKeyName(CATALOG);
        dataSource.setDataSourceType(org.yarina.client.api.constant.Types.DataSourceType.KAFKA);
        dataSource.setService(service);
        return dataSource;
    }

    /** Manipulator side needs a concrete Spark DataSourceType. */
    private static DataSourceDTO processorDataSource(String bootstrap) {
        DataSourceDTO dataSource = dataSource(bootstrap);
        dataSource.setDataSourceType(org.yarina.client.api.constant.Types.DataSourceType.FILE);
        return dataSource;
    }
}
