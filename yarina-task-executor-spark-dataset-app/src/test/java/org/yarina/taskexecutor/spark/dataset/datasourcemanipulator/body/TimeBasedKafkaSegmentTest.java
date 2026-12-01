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

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Layout;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.DataFrameReader;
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
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetSourceDTO;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskDTO;
import org.yarina.client.api.dto.task.SourceConfDTO;
import org.yarina.client.api.exception.TaskConfigurationException;
import org.yarina.client.api.utils.DateTimeUtils;
import org.yarina.client.rest.config.ConfigRestClientApi;
import org.yarina.spark.kafka.catalog.KafkaOptionsResolver;

import java.io.Serializable;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Tests for broker-side time-indexing in {@link TimeBasedKafkaSparkTaskProcessorBody}. */
class TimeBasedKafkaSegmentTest {

    private static final String CATALOG = "mykafka";
    private static final String TARGET = "orders_dds";
    private static final OffsetDateTime START = OffsetDateTime.parse("2026-01-01T00:00:00Z");
    private static final OffsetDateTime END = START.plusHours(3);

    private static SparkSession spark;

    @BeforeAll
    static void setUpSpark() {
        spark = SparkSession.builder()
                .master("local[1]")
                .appName("TimeBasedKafkaSegmentTest")
                .config("spark.ui.enabled", "false")
                .config("spark.sql.shuffle.partitions", "1")
                .getOrCreate();
    }

    @AfterAll
    static void stopSpark() {
        if (spark != null) {
            spark.stop();
        }
    }

    @Test
    void intervalIsPassedAsIsoTimestampOptionsToTheCatalog() throws Exception {
        RecordingFixture fixture = fixture(rows("t0", "t1", "t2", "t3"));
        fixture.body.readSegment(fixture.source, START, END);

        verify(fixture.reader).option(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP,
                DateTimeUtils.formatDateTimeFormatWithTZ(START));
        verify(fixture.reader).option(KafkaOptionsResolver.OPT_ENDING_TIMESTAMP,
                DateTimeUtils.formatDateTimeFormatWithTZ(END));
        verify(fixture.reader).table(CATALOG + ".orders");
    }

    @Test
    void catalogReturningAWiderSegmentIsTrimmedByTheSafetyFilter() throws Exception {
        // The broker may return t3 because of millisecond rounding; the body must still use [start, end).
        RecordingFixture fixture = fixture(rows("t0", "t1", "t2", "t3"));
        Dataset<Row> filtered = fixture.body.readAndFilterSegment(fixture.source, START, END, "timestamp");

        assertEquals(2, filtered.count());
        assertEquals(Set.of("t1", "t2"), uids(filtered));
    }

    @Test
    void catalogWithoutTimeIndexSupportFailsWithConfigurationException() throws Exception {
        RecordingFixture fixture = fixture(rows("t1"));
        when(fixture.reader.table(anyString()))
                .thenThrow(new IllegalArgumentException("Unknown option " + KafkaOptionsResolver.OPT_STARTING_TIMESTAMP));

        TaskConfigurationException error = assertThrows(TaskConfigurationException.class,
                () -> fixture.body.readSegment(fixture.source, START, END));
        assertTrue(error.getMessage().contains("does not support startingTimestamp/endingTimestamp"));
        assertTrue(error.getMessage().contains("upgrade yarina-spark-kafka-catalog"));
    }

    @Test
    void readLogsIntervalSourceAndRowCounts() throws Exception {
        RecordingFixture fixture = fixture(rows("t0", "t1", "t2", "t3"));
        CapturingAppender appender = new CapturingAppender();
        appender.start();
        Configuration configuration = ((LoggerContext) LogManager.getContext(false)).getConfiguration();
        LoggerConfig loggerConfig = configuration.getLoggerConfig(TimeBasedKafkaSparkTaskProcessorBody.class.getName());
        boolean newLogger = !loggerConfig.getName().equals(TimeBasedKafkaSparkTaskProcessorBody.class.getName());
        if (newLogger) {
            loggerConfig = new LoggerConfig(TimeBasedKafkaSparkTaskProcessorBody.class.getName(), Level.INFO, true);
            configuration.addLogger(TimeBasedKafkaSparkTaskProcessorBody.class.getName(), loggerConfig);
        }
        loggerConfig.addAppender(appender, Level.INFO, null);
        ((LoggerContext) LogManager.getContext(false)).updateLoggers();
        try {
            fixture.body.readAndFilterSegment(fixture.source, START, END, "timestamp");
            String log = String.join("\n", appender.messages);
            assertTrue(log.contains("intervalStart=" + DateTimeUtils.formatDateTimeFormatWithTZ(START)), log);
            assertTrue(log.contains("intervalEnd=" + DateTimeUtils.formatDateTimeFormatWithTZ(END)), log);
            assertTrue(log.contains("sourceKey=orders"), log);
            assertTrue(log.contains("catalog=" + CATALOG), log);
            assertTrue(log.contains("rowsBeforeFilter=4"), log);
            assertTrue(log.contains("rowsAfterFilter=2"), log);
        } finally {
            loggerConfig.removeAppender(appender.getName());
            if (newLogger) {
                configuration.removeLogger(TimeBasedKafkaSparkTaskProcessorBody.class.getName());
            }
            appender.stop();
            ((LoggerContext) LogManager.getContext(false)).updateLoggers();
        }
    }

    @Test
    void boundariesAreInclusiveStartExclusiveEnd() throws Exception {
        RecordingFixture fixture = fixture(rows("t0", "t1", "t2", "t3"));
        Dataset<Row> filtered = fixture.body.readAndFilterSegment(fixture.source, START, END, "timestamp");
        assertEquals(Set.of("t1", "t2"), uids(filtered));
    }

    private static RecordingFixture fixture(Dataset<Row> batch) throws Exception {
        SparkSession session = spy(spark);
        DataFrameReader reader = mock(DataFrameReader.class);
        when(session.read()).thenReturn(reader);
        when(reader.option(anyString(), anyString())).thenReturn(reader);
        when(reader.table(anyString())).thenReturn(batch);

        TimeBasedKafkaSparkTaskProcessorBody body = spy(new TimeBasedKafkaSparkTaskProcessorBody(
                mock(ConfigRestClientApi.class), spark, null, null));
        doReturn(session).when(body).getSparkSession();
        KafkaSparkProcessorBodyAbstract.KafkaSource source = source(body);
        return new RecordingFixture(body, source, reader);
    }

    private static KafkaSparkProcessorBodyAbstract.KafkaSource source(TimeBasedKafkaSparkTaskProcessorBody body)
            throws Exception {
        DataSetDTO source = dataSet("orders");
        DataSetDTO target = dataSet(TARGET);
        target.getSources().put("orders", new DataSetSourceDTO());
        SourceConfDTO conf = new SourceConfDTO();
        conf.setTargetDataSetKeyName(TARGET);
        conf.getDataSets().put(TARGET, target);
        conf.getDataSets().put("orders", source);
        DataSourceDTO kafka = new DataSourceDTO();
        kafka.setKeyName(CATALOG);
        kafka.setDataSourceType(Types.DataSourceType.KAFKA);
        conf.getDataSources().put(CATALOG, kafka);
        return body.resolveKafkaSources(conf, task()).sources().get(0);
    }

    private static DataSetDTO dataSet(String key) {
        DataSetDTO dataSet = new DataSetDTO();
        dataSet.setKeyName(key);
        dataSet.setTableName(key);
        dataSet.setDataSourceKeyName(CATALOG);
        dataSet.setDatabaseSchemaName("public");
        dataSet.setColumnSchema(new ArrayList<>());
        return dataSet;
    }

    private static ScheduledTaskDTO task() {
        ScheduledTaskDTO task = new ScheduledTaskDTO();
        task.setName("segment-test");
        task.setDataSetKeyName(TARGET);
        task.setTaskProcessorArgs(new HashMap<>());
        return task;
    }

    private static Dataset<Row> rows(String... uids) {
        StructType schema = new StructType(new StructField[]{
                new StructField("uid", DataTypes.StringType, false, Metadata.empty()),
                new StructField("timestamp", DataTypes.TimestampType, true, Metadata.empty())
        });
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < uids.length; i++) {
            // One row before start, one at start, one inside, and the last one exactly at end.
            OffsetDateTime moment = i == uids.length - 1 ? END : START.plusHours(i - 1L);
            rows.add(RowFactory.create(uids[i], Timestamp.from(moment.toInstant())));
        }
        return spark.createDataFrame(rows, schema);
    }

    private static Set<String> uids(Dataset<Row> batch) {
        return batch.select("uid").collectAsList().stream().map(row -> row.getString(0)).collect(Collectors.toSet());
    }

    private record RecordingFixture(TimeBasedKafkaSparkTaskProcessorBody body,
                                    KafkaSparkProcessorBodyAbstract.KafkaSource source,
                                    DataFrameReader reader) {
    }

    private static final class CapturingAppender extends AbstractAppender {
        private final List<String> messages = new CopyOnWriteArrayList<>();

        private CapturingAppender() {
            super("time-based-segment-capture", null,
                    (Layout<? extends Serializable>) PatternLayout.newBuilder().withPattern("%m").build(), false);
        }

        @Override
        public void append(LogEvent event) {
            messages.add(event.getMessage().getFormattedMessage());
        }
    }
}
