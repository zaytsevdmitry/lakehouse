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

import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.spark.sql.connector.read.Batch;
import org.apache.spark.sql.connector.read.InputPartition;
import org.apache.spark.sql.connector.read.PartitionReaderFactory;
import org.apache.spark.sql.types.StructType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Batch read of a Kafka topic.
 *
 * <p>Two ways to select a segment are supported: {@code startingOffsets}/{@code endingOffsets}
 * ({@code earliest}, {@code latest} or a JSON offset map), or the broker-time bounds
 * {@code startingTimestamp}/{@code endingTimestamp} resolved through {@code offsetsForTimes}. The
 * timestamp options take precedence and are intentionally incompatible with explicit offset bounds.
 */
public final class KafkaBatch implements Batch {

    private final String topic;
    private final StructType schema;
    private final Map<String, String> options;

    public KafkaBatch(String topic, StructType schema, Map<String, String> options) {
        this.topic = topic;
        this.schema = schema;
        this.options = new HashMap<>(options);
    }

    @Override
    public InputPartition[] planInputPartitions() {
        KafkaTimestampOptions timestamps = KafkaTimestampOptions.resolve(options);
        if (!timestamps.isEmpty()) {
            return planTimestampPartitions(timestamps);
        }
        String starting = KafkaOptionsResolver.option(options, KafkaOptionsResolver.OPT_STARTING_OFFSETS);
        String ending = KafkaOptionsResolver.option(options, KafkaOptionsResolver.OPT_ENDING_OFFSETS);
        if (starting == null || starting.isBlank()) {
            starting = KafkaOffset.EARLIEST;
        }
        if (ending == null || ending.isBlank()) {
            ending = KafkaOffset.LATEST;
        }
        KafkaOffset startOffset = KafkaOffset.fromJson(starting, topic);
        KafkaOffset endOffset = KafkaOffset.fromJson(ending, topic);

        try (KafkaConsumer<byte[], byte[]> consumer = KafkaConsumerFactory.create(options)) {
            Map<Integer, Long> beginning = KafkaConsumerFactory.beginningOffsets(consumer, topic);
            Map<Integer, Long> start = resolve(startOffset, beginning, consumer, true);
            Map<Integer, Long> end = resolve(endOffset, beginning, consumer, false);

            List<InputPartition> partitions = new ArrayList<>();
            for (Map.Entry<Integer, Long> entry : start.entrySet()) {
                int partition = entry.getKey();
                long from = entry.getValue();
                long to = end.getOrDefault(partition, from);
                if (to > from) {
                    partitions.add(new KafkaPartition(topic, partition, from, to, options));
                }
            }
            return partitions.toArray(new InputPartition[0]);
        }
    }

    /** Resolve a broker-time segment into half-open per-partition offsets on the driver. */
    private InputPartition[] planTimestampPartitions(KafkaTimestampOptions timestamps) {
        List<InputPartition> partitions = new ArrayList<>();
        // A dedicated short-lived consumer: the executor consumers have a different lifecycle.
        try (KafkaConsumer<byte[], byte[]> consumer = KafkaConsumerFactory.create(options)) {
            for (KafkaOffsetResolver.Segment segment : KafkaOffsetResolver.resolve(topic, consumer, timestamps)) {
                partitions.add(new KafkaPartition(topic, segment.partition(), segment.startOffset(),
                        segment.endOffset(), options));
            }
        }
        return partitions.toArray(new InputPartition[0]);
    }

    private Map<Integer, Long> resolve(KafkaOffset offset, Map<Integer, Long> beginning,
                                       KafkaConsumer<byte[], byte[]> consumer, boolean isStart) {
        if (offset.isEarliest()) {
            return beginning;
        }
        if (offset.isLatest()) {
            return KafkaConsumerFactory.endOffsets(consumer, topic);
        }
        Map<Integer, Long> fallback = isStart
                ? beginning
                : KafkaConsumerFactory.endOffsets(consumer, topic);
        return KafkaConsumerFactory.resolveOffsets(offset, topic, fallback, consumer);
    }

    @Override
    public PartitionReaderFactory createReaderFactory() {
        return new KafkaPartitionReaderFactory(schema, options);
    }
}
