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

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.connector.write.DataWriter;
import org.apache.spark.sql.connector.write.WriterCommitMessage;
import org.apache.spark.sql.types.StructType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Writes Spark rows to Kafka. Records are sent asynchronously; {@link #commit()} flushes the
 * producer and waits for all acknowledgements. Kafka cannot roll back, so {@link #abort()} only
 * logs the situation (at-least-once semantics).
 */
public final class KafkaDataWriter implements DataWriter<InternalRow> {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaDataWriter.class);
    private final String topic;
    private final StructType schema;
    private final String keyColumn;
    private final String valueFormat;
    private final Map<String, String> options;
    private final Set<String> excludedColumns;
    private final String producerCacheKey;
    private final int partitionId;
    private final long taskId;
    private final List<Future<RecordMetadata>> futures = new ArrayList<>();
    private KafkaProducer<byte[], byte[]> producer;

    public KafkaDataWriter(String topic, StructType schema, String keyColumn, String valueFormat,
                           Map<String, String> options, String producerCacheKey,
                           int partitionId, long taskId) {
        this(topic, schema, keyColumn, valueFormat, options, producerCacheKey,
                partitionId, taskId, KafkaTableSchema.columnsToExclude(schema));
    }

    public KafkaDataWriter(String topic, StructType schema, String keyColumn, String valueFormat,
                           Map<String, String> options, String producerCacheKey,
                           int partitionId, long taskId, Set<String> excludedColumns) {
        this.topic = topic;
        this.schema = schema;
        this.keyColumn = keyColumn;
        this.valueFormat = valueFormat;
        this.options = options;
        this.excludedColumns = KafkaTableSchema.immutableCaseInsensitiveSet(excludedColumns);
        this.producerCacheKey = producerCacheKey;
        this.partitionId = partitionId;
        this.taskId = taskId;
    }

    @Override
    public void write(InternalRow row) throws IOException {
        if (producer == null) {
            producer = KafkaProducerFactory.getOrCreate(producerCacheKey, options);
        }
        ProducerRecord<byte[], byte[]> record =
                KafkaRecordSerializer.serialize(row, schema, topic, keyColumn, valueFormat,
                        excludedColumns);
        futures.add(producer.send(record, (metadata, error) -> {
            if (error != null) {
                LOG.error("Kafka broker rejected a record for topic {}", topic, error);
            }
        }));
    }

    @Override
    public WriterCommitMessage commit() throws IOException {
        if (producer == null) {
            return new KafkaWriteCommitMessage(partitionId, taskId, 0);
        }
        String timeoutOption = KafkaOptionsResolver.option(
                options, KafkaOptionsResolver.OPT_REQUEST_TIMEOUT_MS);
        long timeoutMs = timeoutOption == null ? 35_000L : Long.parseLong(timeoutOption) + 5_000L;
        try {
            producer.flush();
            for (Future<RecordMetadata> future : futures) {
                future.get(timeoutMs, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for Kafka acknowledgements", e);
        } catch (ExecutionException e) {
            throw new IOException("Kafka broker rejected a record", e.getCause());
        } catch (TimeoutException e) {
            throw new IOException("Timed out waiting for Kafka acknowledgements", e);
        }
        return new KafkaWriteCommitMessage(partitionId, taskId, futures.size());
    }

    @Override
    public void abort() {
        LOG.warn("Kafka writer for topic {} (partition {}, task {}) aborted; Kafka is append-only "
                        + "— already sent records cannot be rolled back (at-least-once delivery)",
                topic, partitionId, taskId);
        futures.clear();
    }

    @Override
    public void close() {
        // The producer is cached and shared by task writers; it is flushed on commit.
    }
}
