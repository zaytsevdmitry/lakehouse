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
import org.apache.spark.sql.SparkSession;
import org.springframework.stereotype.Service;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskDTO;
import org.yarina.client.api.dto.task.SourceConfDTO;
import org.yarina.client.api.exception.TaskConfigurationException;
import org.yarina.client.api.exception.TaskFailedException;
import org.yarina.client.api.utils.DateTimeUtils;
import org.yarina.client.rest.config.ConfigRestClientApi;
import org.yarina.spark.kafka.catalog.KafkaOptionsResolver;
import org.yarina.spark.kafka.catalog.KafkaTableSchema;
import org.yarina.taskexecutor.api.datasource.DataSourceManipulator;
import org.yarina.taskexecutor.api.datasource.DataSourceManipulatorFactory;
import org.yarina.taskexecutor.api.factory.SQLTemplateFactory;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * One-shot Kafka ingestion for a time interval.
 *
 * <p>Kafka topic datasets are resolved from the target dataset declared by
 * {@link ScheduledTaskDTO#getDataSetKeyName()}: the target's {@code sources} are looked up in
 * {@code SourceConfDTO.dataSets}, and only sources whose datasource has
 * {@code dataSourceType = kafka} are read. Several topics may be resolved; each one is registered as
 * its own global temp view before the single MERGE is executed.
 *
 * <p>Messages are selected by the Kafka <em>broker</em> timestamp exposed as the read-only
 * {@code timestamp} column of {@code yarina-spark-kafka-catalog}, not by an event-time field of the
 * JSON payload. The interval comes from {@link ScheduledTaskDTO#getIntervalStartDateTime()} and
 * {@link ScheduledTaskDTO#getIntervalEndDateTime()} and is parsed exclusively with
 * {@link DateTimeUtils#parseDateTimeFormatWithTZ(String)}. {@code start} is inclusive, {@code end}
 * is exclusive.
 *
 * <p>There is no streaming query and no checkpoint: each topic is read once as the broker-side segment
 * {@code [start, end)} using the catalog's {@code startingTimestamp}/{@code endingTimestamp} options
 * ({@code offsetsForTimes}), so only the requested messages are shipped to Spark. The broker timestamp
 * filter is applied again in Spark as a boundary safeguard, and the MERGE is idempotent on the target
 * primary/unique key.
 */
@Service("timeBasedKafkaSparkTaskProcessorBody")
public class TimeBasedKafkaSparkTaskProcessorBody extends KafkaSparkProcessorBodyAbstract {

    public static final String ARG_TIMESTAMP_COLUMN = "timestampColumn";
    public static final String DEFAULT_TIMESTAMP_COLUMN = KafkaTableSchema.COLUMN_TIMESTAMP;

    public TimeBasedKafkaSparkTaskProcessorBody(
            ConfigRestClientApi configRestClientApi,
            SparkSession sparkSession,
            DataSourceManipulatorFactory dataSourceManipulatorFactory,
            SQLTemplateFactory sqlTemplateFactory) {
        super(configRestClientApi, sparkSession, dataSourceManipulatorFactory, sqlTemplateFactory);
    }

    @Override
    public void run(ScheduledTaskDTO scheduledTaskDTO) throws TaskFailedException, TaskConfigurationException {
        if (scheduledTaskDTO == null) {
            throw new TaskConfigurationException("ScheduledTaskDTO is required");
        }
        OffsetDateTime start = parseInterval(scheduledTaskDTO.getIntervalStartDateTime(), "intervalStartDateTime");
        OffsetDateTime end = parseInterval(scheduledTaskDTO.getIntervalEndDateTime(), "intervalEndDateTime");
        if (!start.isBefore(end)) {
            throw new TaskConfigurationException("Invalid interval: intervalStartDateTime="
                    + DateTimeUtils.formatDateTimeFormatWithTZ(start) + " must be before intervalEndDateTime="
                    + DateTimeUtils.formatDateTimeFormatWithTZ(end));
        }

        Map<String, String> args = args(scheduledTaskDTO);
        String timestampColumn = args.getOrDefault(ARG_TIMESTAMP_COLUMN, DEFAULT_TIMESTAMP_COLUMN);
        if (timestampColumn == null || timestampColumn.isBlank()) {
            timestampColumn = DEFAULT_TIMESTAMP_COLUMN;
        }

        bindConfigRestClientApi();
        SourceConfDTO sourceConf = configRestClientApi.getSourceConfDTO(scheduledTaskDTO.getDataSetKeyName());
        KafkaSourceResolution resolution = resolveKafkaSources(sourceConf, scheduledTaskDTO);
        List<KafkaSource> sources = resolution.sources();
        String sourceKeyColumn = resolution.sourceKeyColumn();
        String sourceTables = sources.stream().map(KafkaSource::sourceTable).collect(Collectors.joining(", "));
        DataSourceManipulator targetManipulator = targetManipulator(scheduledTaskDTO);

        log().info("Starting Kafka time-based task target={} sources=[{}] interval=[{}, {}) timestampColumn={}",
                scheduledTaskDTO.getDataSetKeyName(), sourceTables,
                DateTimeUtils.formatDateTimeFormatWithTZ(start),
                DateTimeUtils.formatDateTimeFormatWithTZ(end), timestampColumn);

        // The broker returns only the [start, end) segment. The Spark-side filter below is a safety
        // net for millisecond rounding and for a catalog returning a wider segment. No offsets are
        // committed and no checkpoint is used.
        List<Dataset<Row>> filteredStreams = new ArrayList<>();
        for (KafkaSource source : sources) {
            Dataset<Row> batch = readAndFilterSegment(source, start, end, timestampColumn);
            filteredStreams.add(tagSource(batch, sourceKeyColumn, source.keyName()));
        }
        Dataset<Row> filtered = unionSources(filteredStreams);
        long rows = filtered.count();
        if (rows == 0) {
            log().info("No Kafka messages with {} in [{}, {}) for target={}",
                    timestampColumn, DateTimeUtils.formatDateTimeFormatWithTZ(start),
                    DateTimeUtils.formatDateTimeFormatWithTZ(end), scheduledTaskDTO.getDataSetKeyName());
            return;
        }

        Map<String, Dataset<Row>> partitions = splitBatches(filtered, sources, sourceKeyColumn);
        String baseViewName = "time_batch_" + UUID.randomUUID().toString().replace("-", "");
        Map<String, String> qualifiedViews = new LinkedHashMap<>();
        int index = 0;
        for (KafkaSource source : sources) {
            String viewName = batchViewName(baseViewName, source.keyName(), index++, sources.size());
            qualifiedViews.put(source.keyName(), registerBatchView(partitions.get(source.keyName()), viewName));
        }
        log().info("views={} rows={} sources=[{}]", qualifiedViews.values(), rows, sourceTables);
        long merged;
        try {
            merged = executeMerge(scheduledTaskDTO, sourceConf, targetManipulator, sources, qualifiedViews);
            log().info("Kafka time-based MERGE finished target={} interval=[{}, {}) rows={}",
                    scheduledTaskDTO.getDataSetKeyName(), DateTimeUtils.formatDateTimeFormatWithTZ(start),
                    DateTimeUtils.formatDateTimeFormatWithTZ(end), merged);
        } finally {
            dropBatchViews(qualifiedViews.values());
        }
    }

    /**
     * Read one topic through the catalog's broker time index. The interval is formatted with
     * {@link DateTimeUtils} and passed as {@code startingTimestamp}/{@code endingTimestamp}; no offset
     * options are used. A catalog without time-index support is a hard configuration error: silently
     * falling back to a full topic read would be exactly the behaviour this body must avoid.
     */
    protected Dataset<Row> readSegment(KafkaSource source, OffsetDateTime start, OffsetDateTime end)
            throws TaskConfigurationException {
        try {
            return getSparkSession().read()
                    .option(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP,
                            DateTimeUtils.formatDateTimeFormatWithTZ(start))
                    .option(KafkaOptionsResolver.OPT_ENDING_TIMESTAMP,
                            DateTimeUtils.formatDateTimeFormatWithTZ(end))
                    .table(source.sourceTable());
        } catch (IllegalArgumentException | UnsupportedOperationException e) {
            if (isTimeIndexUnsupported(e)) {
                throw new TaskConfigurationException("Kafka catalog '" + source.catalogName()
                        + "' does not support startingTimestamp/endingTimestamp time-index; upgrade "
                        + "yarina-spark-kafka-catalog to a version with broker time-index support", e);
            }
            throw e;
        }
    }

    /** Read the broker-side segment and re-apply the half-open timestamp filter as a safeguard. */
    protected Dataset<Row> readAndFilterSegment(
            KafkaSource source, OffsetDateTime start, OffsetDateTime end, String timestampColumn)
            throws TaskConfigurationException {
        Dataset<Row> batch = readSegment(source, start, end);
        long rowsBeforeFilter = batch.count();
        Dataset<Row> filtered = filterByBrokerTimestamp(batch, timestampColumn, start, end);
        long rowsAfterFilter = filtered.count();
        log().info("Kafka time-based read sourceKey={} catalog={} table={} intervalStart={} "
                        + "intervalEnd={} rowsBeforeFilter={} rowsAfterFilter={}",
                source.keyName(), source.catalogName(), source.sourceTable(),
                DateTimeUtils.formatDateTimeFormatWithTZ(start), DateTimeUtils.formatDateTimeFormatWithTZ(end),
                rowsBeforeFilter, rowsAfterFilter);
        return filtered;
    }

    private boolean isTimeIndexUnsupported(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof UnsupportedOperationException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.contains(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP)
                    || message.contains(KafkaOptionsResolver.OPT_ENDING_TIMESTAMP))) {
                return true;
            }
        }
        return false;
    }

    /** Parse with DateTimeUtils only; invalid/empty values are configuration errors. */
    private OffsetDateTime parseInterval(String value, String field) throws TaskConfigurationException {
        if (value == null || value.isBlank()) {
            throw new TaskConfigurationException("Missing required interval field '" + field + "'");
        }
        try {
            OffsetDateTime parsed = DateTimeUtils.parseDateTimeFormatWithTZ(value);
            if (parsed == null) {
                throw new TaskConfigurationException("Invalid ISO offset datetime in '" + field + "': " + value);
            }
            return parsed;
        } catch (DateTimeParseException e) {
            throw new TaskConfigurationException("Invalid ISO offset datetime in '" + field + "': " + value, e);
        }
    }
}
