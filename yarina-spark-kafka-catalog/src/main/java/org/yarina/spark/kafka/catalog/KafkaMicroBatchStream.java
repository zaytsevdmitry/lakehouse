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
import org.apache.spark.sql.connector.read.InputPartition;
import org.apache.spark.sql.connector.read.PartitionReaderFactory;
import org.apache.spark.sql.connector.read.streaming.MicroBatchStream;
import org.apache.spark.sql.connector.read.streaming.Offset;
import org.apache.spark.sql.connector.read.streaming.ReadLimit;
import org.apache.spark.sql.types.StructType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Micro-batch source for a Kafka topic.
 *
 * <p>Offset boundaries are queried from the brokers with a short-lived consumer; data is read by
 * {@link KafkaPartitionReader}. {@code maxOffsetsPerTrigger} limits the total number of new records
 * in a batch (partitions are processed in ascending order).
 */
public final class KafkaMicroBatchStream implements MicroBatchStream {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaMicroBatchStream.class);

    private final String topic;
    private final StructType schema;
    private final Map<String, String> options;
    private final long maxOffsetsPerTrigger;
    @SuppressWarnings("java:S3077") // assigned once before the stream is shared with Spark
    private volatile KafkaOffset initialOffset;
    private volatile KafkaOffset lastOffset;

    public KafkaMicroBatchStream(String topic, StructType schema, Map<String, String> options) {
        this.topic = topic;
        this.schema = schema;
        this.options = new HashMap<>(options);
        this.maxOffsetsPerTrigger = parseMaxOffsets(
                KafkaOptionsResolver.option(options, KafkaOptionsResolver.OPT_MAX_OFFSETS_PER_TRIGGER));
    }

    private static long parseMaxOffsets(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            return parsed > 0 ? parsed : 0L;
        } catch (NumberFormatException e) {
            LOG.warn("Ignoring invalid maxOffsetsPerTrigger value");
            return 0L;
        }
    }

    @Override
    public Offset initialOffset() {
        if (initialOffset != null) {
            return initialOffset;
        }
        KafkaOffset configured = parseOffset(
                KafkaOptionsResolver.option(options, KafkaOptionsResolver.OPT_STARTING_OFFSETS));
        try (KafkaConsumer<byte[], byte[]> consumer = KafkaConsumerFactory.create(options)) {
            Map<Integer, Long> beginning = KafkaConsumerFactory.beginningOffsets(consumer, topic);
            Map<Integer, Long> start;
            if (configured == null || configured.isEarliest()) {
                start = beginning;
            } else if (configured.isLatest()) {
                start = KafkaConsumerFactory.endOffsets(consumer, topic);
            } else {
                start = KafkaConsumerFactory.resolveOffsets(configured, topic, beginning, consumer);
            }
            initialOffset = new KafkaOffset(topic, start);
            return initialOffset;
        }
    }

    /** Spark calls this overload when it is available (Spark 3.5 uses {@link #latestOffset()}). */
    public Offset latestOffset(Offset startOffset, ReadLimit limit) {
        KafkaOffset start = explicitOffset(asKafkaOffset(startOffset == null ? initialOffset() : startOffset));
        if (start == null) {
            start = (KafkaOffset) initialOffset();
        }
        try (KafkaConsumer<byte[], byte[]> consumer = KafkaConsumerFactory.create(options)) {
            Map<Integer, Long> end = KafkaConsumerFactory.endOffsets(consumer, topic);
            KafkaOffset endOffset = new KafkaOffset(topic, end);
            KafkaOffset result = KafkaOffset.cap(start, endOffset, maxOffsetsPerTrigger);
            lastOffset = result;
            return result;
        }
    }

    @Override
    public Offset latestOffset() {
        return latestOffset(lastOffset == null ? initialOffset() : lastOffset, null);
    }

    @Override
    public Offset deserializeOffset(String json) {
        return KafkaOffset.fromJson(json, topic);
    }

    @Override
    public void commit(Offset offset) {
        if (offset instanceof KafkaOffset kafkaOffset) {
            lastOffset = kafkaOffset;
        }
    }

    @Override
    public void stop() {
        // Consumers are short-lived and are closed by each reader/offset query.
    }

    @Override
    public InputPartition[] planInputPartitions(Offset startOffset, Offset endOffset) {
        KafkaOffset start = explicitOffset(asKafkaOffset(startOffset == null ? initialOffset() : startOffset));
        KafkaOffset end = explicitOffset(asKafkaOffset(endOffset == null ? latestOffset() : endOffset));
        if (start == null || end == null) {
            return new InputPartition[0];
        }

        Map<Integer, Long> endOffsets = end.offsets();
        List<InputPartition> partitions = new ArrayList<>();
        for (Map.Entry<Integer, Long> entry : start.offsets().entrySet()) {
            int partition = entry.getKey();
            long from = entry.getValue();
            long to = endOffsets.getOrDefault(partition, from);
            if (to > from) {
                partitions.add(new KafkaPartition(topic, partition, from, to, options));
            }
        }
        return partitions.toArray(new InputPartition[0]);
    }

    @Override
    public PartitionReaderFactory createReaderFactory() {
        return new KafkaPartitionReaderFactory(schema, options);
    }

    /** Turn symbolic offsets into explicit offsets using a short-lived consumer. */
    private KafkaOffset explicitOffset(KafkaOffset offset) {
        if (offset == null) {
            return null;
        }
        if (!offset.isSymbolic()) {
            return offset;
        }
        try (KafkaConsumer<byte[], byte[]> consumer = KafkaConsumerFactory.create(options)) {
            Map<Integer, Long> beginning = KafkaConsumerFactory.beginningOffsets(consumer, topic);
            if (offset.isEarliest()) {
                return new KafkaOffset(topic, beginning);
            }
            return new KafkaOffset(topic, KafkaConsumerFactory.endOffsets(consumer, topic));
        }
    }

    private KafkaOffset asKafkaOffset(Offset offset) {
        if (offset == null) {
            return null;
        }
        if (offset instanceof KafkaOffset kafkaOffset) {
            return kafkaOffset;
        }
        return KafkaOffset.fromJson(offset.json(), topic);
    }

    private KafkaOffset parseOffset(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        return KafkaOffset.fromJson(json, topic);
    }
}
