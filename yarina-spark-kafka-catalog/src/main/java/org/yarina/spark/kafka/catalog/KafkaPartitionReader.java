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

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.connector.read.PartitionReader;
import org.apache.spark.sql.types.StructType;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;

/** Reads a half-open range of one Kafka partition and parses JSON values into internal rows. */
public final class KafkaPartitionReader implements PartitionReader<InternalRow> {

    private static final Duration POLL_TIMEOUT = Duration.ofMillis(500);
    private static final int MAX_EMPTY_POLLS = 3;

    private final StructType schema;
    private final String topic;
    private final int partition;
    private final long startOffset;
    private final long endOffset;
    private final Queue<ConsumerRecord<byte[], byte[]>> buffer = new ArrayDeque<>();
    private final KafkaConsumer<byte[], byte[]> consumer;
    private InternalRow current;
    private boolean finished;
    private boolean consumerClosed;
    private int emptyPolls;

    public KafkaPartitionReader(KafkaPartition partitionInfo, StructType schema, Map<String, String> factoryOptions) {
        this.schema = schema;
        this.topic = partitionInfo.topic();
        this.partition = partitionInfo.partition();
        this.startOffset = partitionInfo.startOffset();
        this.endOffset = partitionInfo.endOffset();

        Map<String, String> options = new HashMap<>(factoryOptions);
        options.putAll(partitionInfo.options());
        if (startOffset >= endOffset) {
            this.consumer = null;
            this.finished = true;
            return;
        }
        this.consumer = KafkaConsumerFactory.create(options);
        TopicPartition topicPartition = new TopicPartition(topic, partition);
        this.consumer.assign(java.util.Collections.singletonList(topicPartition));
        this.consumer.seek(topicPartition, startOffset);
    }

    @Override
    public boolean next() {
        current = null;
        while (true) {
            if (!buffer.isEmpty()) {
                ConsumerRecord<byte[], byte[]> record = buffer.poll();
                if (record.offset() >= endOffset) {
                    finished = true;
                    closeConsumer();
                    return false;
                }
                current = KafkaRowDeserializer.deserialize(
                        record.value(), schema,
                        record.timestamp(), record.offset(),
                        Long.valueOf(record.value() == null ? 0 : record.value().length));
                return true;
            }
            if (finished || consumer == null) {
                return false;
            }
            ConsumerRecords<byte[], byte[]> records = consumer.poll(POLL_TIMEOUT);
            if (records.isEmpty()) {
                // Compacted/empty offsets may never produce a record: do not block a batch forever.
                if (++emptyPolls >= MAX_EMPTY_POLLS) {
                    finished = true;
                    closeConsumer();
                    return false;
                }
                continue;
            }
            emptyPolls = 0;
            for (ConsumerRecord<byte[], byte[]> record : records) {
                if (record.partition() == partition
                        && record.offset() >= startOffset
                        && record.offset() < endOffset) {
                    buffer.add(record);
                }
            }
        }
    }

    @Override
    public InternalRow get() {
        if (current == null) {
            throw new IllegalStateException("next() must be called before get()");
        }
        return current;
    }

    @Override
    public void close() {
        finished = true;
        buffer.clear();
        closeConsumer();
    }

    private void closeConsumer() {
        if (consumer != null && !consumerClosed) {
            consumerClosed = true;
            consumer.close(Duration.ofSeconds(5));
        }
    }
}
