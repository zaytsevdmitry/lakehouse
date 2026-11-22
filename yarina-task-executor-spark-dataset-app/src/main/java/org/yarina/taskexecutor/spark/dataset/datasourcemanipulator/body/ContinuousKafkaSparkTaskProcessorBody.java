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
import org.apache.spark.sql.streaming.DataStreamReader;
import org.apache.spark.sql.streaming.DataStreamWriter;
import org.apache.spark.sql.streaming.StreamingQuery;
import org.apache.spark.sql.streaming.StreamingQueryException;
import org.apache.spark.sql.streaming.Trigger;
import org.springframework.stereotype.Service;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskDTO;
import org.yarina.client.api.dto.task.SourceConfDTO;
import org.yarina.client.api.exception.TaskConfigurationException;
import org.yarina.client.api.exception.TaskFailedException;
import org.yarina.client.rest.config.ConfigRestClientApi;
import org.yarina.taskexecutor.api.datasource.DataSourceManipulator;
import org.yarina.taskexecutor.api.datasource.DataSourceManipulatorFactory;
import org.yarina.taskexecutor.api.factory.SQLTemplateFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Continuous Kafka ingestion with bounded micro-batches.
 *
 * <p>Kafka topic datasets are resolved from the target dataset declared by
 * {@link ScheduledTaskDTO#getDataSetKeyName()}: the target's {@code sources} are looked up in
 * {@code SourceConfDTO.dataSets}, and only sources whose datasource has
 * {@code dataSourceType = kafka} are read. Several topics may be resolved; they are tagged,
 * unioned into one streaming query and split back into one global temp view per topic before the MERGE.
 *
 * <p>Offsets are committed only by Spark's checkpoint, *after* the MERGE into Iceberg has returned
 * successfully. This body never calls {@code KafkaConsumer.commitSync/commitAsync}. If the MERGE
 * throws, the exception escapes {@code foreachBatch}, Spark does not advance the checkpoint, and the
 * batch is replayed; idempotency is provided by the primary/unique key of the target dataset.
 *
 * <p>The body is deliberately unaware of the caller: the same instance can be used by a scheduled
 * task or by a streaming service, as long as it receives a {@link ScheduledTaskDTO} and a shared
 * {@link SparkSession}. It never stops the SparkSession; it only stops its own StreamingQuery.
 */
@Service("continuousKafkaSparkTaskProcessorBody")
public class ContinuousKafkaSparkTaskProcessorBody extends KafkaSparkProcessorBodyAbstract {

    public static final String ARG_MAX_ITERATIONS = "maxIterations";
    public static final String ARG_MAX_OFFSETS_PER_TRIGGER = "maxOffsetsPerTrigger";
    public static final String ARG_MAX_BYTES_PER_TRIGGER = "maxBytesPerTrigger";
    public static final String ARG_CHECKPOINT_LOCATION = "checkpointLocation";
    public static final String ARG_TRIGGER_INTERVAL = "triggerInterval";
    /** Optional override used only when a new checkpoint is created; ignored after a restart. */
    public static final String ARG_STARTING_OFFSETS = "startingOffsets";

    private static final long WATCHDOG_POLL_MS = 100L;
    private static final long DEFAULT_WATCHDOG_TIMEOUT_MS = 10L * 60L * 1000L;

    public ContinuousKafkaSparkTaskProcessorBody(
            ConfigRestClientApi configRestClientApi,
            SparkSession sparkSession,
            DataSourceManipulatorFactory dataSourceManipulatorFactory,
            SQLTemplateFactory sqlTemplateFactory) {
        super(configRestClientApi, sparkSession, dataSourceManipulatorFactory, sqlTemplateFactory);
    }

    @Override
    public void run(ScheduledTaskDTO scheduledTaskDTO) throws TaskFailedException, TaskConfigurationException {
        Map<String, String> args = args(scheduledTaskDTO);
        int maxIterations = requiredPositiveInt(args, ARG_MAX_ITERATIONS, "maximum number of batches per run");
        String checkpointLocation = requiredArg(args, ARG_CHECKPOINT_LOCATION, "stable Spark checkpoint path");
        Long maxOffsetsPerTrigger = optionalLongArg(args, ARG_MAX_OFFSETS_PER_TRIGGER, "messages per batch");
        Long maxBytesPerTrigger = optionalLongArg(args, ARG_MAX_BYTES_PER_TRIGGER, "bytes per batch");
        if (maxOffsetsPerTrigger == null && maxBytesPerTrigger == null) {
            throw new TaskConfigurationException("At least one of taskProcessorArgs['"
                    + ARG_MAX_OFFSETS_PER_TRIGGER + "'] or taskProcessorArgs['" + ARG_MAX_BYTES_PER_TRIGGER
                    + "'] must be set for a bounded continuous batch");
        }
        validateCheckpoint(checkpointLocation);

        String triggerInterval = args.get(ARG_TRIGGER_INTERVAL);
        if (triggerInterval != null && triggerInterval.isBlank()) {
            triggerInterval = null;
        }

        bindConfigRestClientApi();
        SourceConfDTO sourceConf = configRestClientApi.getSourceConfDTO(scheduledTaskDTO.getDataSetKeyName());
        KafkaSourceResolution resolution = resolveKafkaSources(sourceConf, scheduledTaskDTO);
        List<KafkaSource> sources = resolution.sources();
        String sourceKeyColumn = resolution.sourceKeyColumn();
        String sourceTables = sources.stream().map(KafkaSource::sourceTable).collect(Collectors.joining(", "));
        DataSourceManipulator targetManipulator = targetManipulator(scheduledTaskDTO);
        long watchdogTimeoutMs = parseWatchdogTimeout(args);

        log().info("Starting Kafka continuous task target={} sources=[{}] maxIterations={} maxOffsets={} maxBytes={} "
                        + "checkpoint={} trigger={}",
                scheduledTaskDTO.getDataSetKeyName(), sourceTables, maxIterations, maxOffsetsPerTrigger,
                maxBytesPerTrigger, checkpointLocation, triggerInterval);

        List<Dataset<Row>> streams = new ArrayList<>();
        for (KafkaSource source : sources) {
            DataStreamReader reader = getSparkSession().readStream();
            if (maxOffsetsPerTrigger != null) {
                reader.option(ARG_MAX_OFFSETS_PER_TRIGGER, maxOffsetsPerTrigger);
            }
            String startingOffsets = args.get(ARG_STARTING_OFFSETS);
            if (startingOffsets != null && !startingOffsets.isBlank()) {
                reader.option(ARG_STARTING_OFFSETS, startingOffsets.trim());
            }
            streams.add(tagSource(reader.table(source.sourceTable()), sourceKeyColumn, source.keyName()));
        }
        Dataset<Row> stream = unionSources(streams);

        AtomicLong processedBatches = new AtomicLong();
        DataStreamWriter<Row> writer = stream.writeStream()
                .option("checkpointLocation", checkpointLocation)
                .foreachBatch((Dataset<Row> batchDF, Long batchId) -> {
                    if (processedBatches.get() >= maxIterations) {
                        log().info("batchId={} skipped: maxIterations={} already reached", batchId, maxIterations);
                        return;
                    }
                    Dataset<Row> limited = limitByBytes(batchDF, maxBytesPerTrigger);
                    long rows = limited.count();
                    if (rows == 0) {
                        log().info("batchId={} is empty, nothing to merge", batchId);
                        return;
                    }
                    Map<String, Dataset<Row>> partitions = splitBatches(limited, sources, sourceKeyColumn);
                    Map<String, String> qualifiedViews = new LinkedHashMap<>();
                    int index = 0;
                    for (KafkaSource source : sources) {
                        String viewName = batchViewName(
                                "continuous_batch_" + batchId, source.keyName(), index++, sources.size());
                        qualifiedViews.put(source.keyName(), registerBatchView(partitions.get(source.keyName()), viewName));
                    }
                    log().info("batchId={} views={} rows={} sources=[{}]", batchId, qualifiedViews.values(), rows,
                            sourceTables);
                    long merged;
                    try {
                        merged = executeMerge(
                                scheduledTaskDTO, sourceConf, targetManipulator, sources, qualifiedViews);
                        // Only count a batch as processed after the MERGE succeeded. If it throws, Spark does
                        // not advance the checkpoint and the same batch is replayed on the next run.
                        processedBatches.incrementAndGet();
                        log().info("batchId={} MERGE finished for target={} rows={} processedBatches={}",
                                batchId, scheduledTaskDTO.getDataSetKeyName(), merged, processedBatches.get());
                    } finally {
                        dropBatchViews(qualifiedViews.values());
                    }
                });
        if (triggerInterval != null) {
            writer.trigger(Trigger.ProcessingTime(triggerInterval));
        }

        StreamingQuery query;
        try {
            query = writer.start();
        } catch (java.util.concurrent.TimeoutException e) {
            throw new TaskFailedException("Cannot start Kafka continuous query for target="
                    + scheduledTaskDTO.getDataSetKeyName() + ", sources=[" + sourceTables + "]", e);
        }
        Thread watchdog = watchdog(query, processedBatches, maxIterations, watchdogTimeoutMs);
        watchdog.start();
        try {
            query.awaitTermination(watchdogTimeoutMs + 60_000L);
        } catch (StreamingQueryException e) {
            if (processedBatches.get() >= maxIterations) {
                // The watchdog stops the query from outside foreachBatch. Spark can interrupt the
                // consumer while it is fetching offsets for the next (unwanted) batch; that shutdown
                // race must not turn a successfully committed run into a task failure.
                log().info("Streaming query terminated while stopping after maxIterations={}; "
                        + "ignoring shutdown exception", maxIterations, e);
            } else {
                throw new TaskFailedException("Kafka continuous batch failed for target="
                        + scheduledTaskDTO.getDataSetKeyName() + ", sources=[" + sourceTables + "]", e);
            }
        } finally {
            stopQuery(query);
            watchdog.interrupt();
        }
        log().info("Kafka continuous task finished target={} processedBatches={}",
                scheduledTaskDTO.getDataSetKeyName(), processedBatches.get());
    }

    private int requiredPositiveInt(Map<String, String> args, String key, String description)
            throws TaskConfigurationException {
        String value = requiredArg(args, key, description);
        try {
            int parsed = Integer.parseInt(value);
            if (parsed <= 0) {
                throw new TaskConfigurationException("taskProcessorArgs['" + key + "'] must be positive, got " + value);
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new TaskConfigurationException("Invalid integer for taskProcessorArgs['" + key + "']: " + value, e);
        }
    }

    private long parseWatchdogTimeout(Map<String, String> args) throws TaskConfigurationException {
        String value = args.get("watchdogTimeoutMs");
        if (value == null || value.isBlank()) {
            return DEFAULT_WATCHDOG_TIMEOUT_MS;
        }
        Long parsed = optionalLongArg(args, "watchdogTimeoutMs", "watchdog timeout in milliseconds");
        return parsed == null ? DEFAULT_WATCHDOG_TIMEOUT_MS : parsed;
    }

    private void validateCheckpoint(String checkpointLocation) {
        if (!pathExists(checkpointLocation)) {
            log().warn("checkpointLocation {} does not exist yet; Spark will create a NEW checkpoint. "
                    + "Reuse the same path on subsequent runs or already processed messages will be replayed.",
                    checkpointLocation);
        }
    }

    private boolean pathExists(String path) {
        try {
            org.apache.hadoop.fs.Path hadoopPath = new org.apache.hadoop.fs.Path(path);
            return hadoopPath.getFileSystem(getSparkSession().sparkContext().hadoopConfiguration()).exists(hadoopPath);
        } catch (Exception e) {
            log().debug("Cannot check checkpoint path {}", path, e);
            return false;
        }
    }

    private Thread watchdog(StreamingQuery query, AtomicLong processedBatches, int maxIterations, long timeoutMs) {
        Thread thread = new Thread(() -> {
            long deadline = System.currentTimeMillis() + timeoutMs;
            try {
                while (query.isActive() && processedBatches.get() < maxIterations
                        && System.currentTimeMillis() < deadline) {
                    Thread.sleep(WATCHDOG_POLL_MS);
                }
                if (processedBatches.get() >= maxIterations) {
                    log().info("Watchdog: maxIterations={} reached, stopping StreamingQuery {}",
                            maxIterations, query.name());
                } else if (query.isActive()) {
                    log().warn("Watchdog: timeout {} ms elapsed after {} batches, stopping StreamingQuery {}",
                            timeoutMs, processedBatches.get(), query.name());
                }
                stopQuery(query);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                log().warn("Watchdog failed to stop StreamingQuery {}", query.name(), e);
            }
        }, "kafka-continuous-watchdog");
        thread.setDaemon(true);
        return thread;
    }

    private void stopQuery(StreamingQuery query) {
        try {
            query.stop();
        } catch (java.util.concurrent.TimeoutException e) {
            log().warn("Timeout while stopping StreamingQuery {}", query.name(), e);
        }
    }
}
