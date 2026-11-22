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

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndTimestamp;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Creates Kafka consumers with resolved secrets and resolves offset boundaries. */
public final class KafkaConsumerFactory {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaConsumerFactory.class);
    private static final Duration METADATA_TIMEOUT = Duration.ofSeconds(30);

    private KafkaConsumerFactory() {
    }

    /** Create a consumer. Secrets are materialized here, never in the catalog/table options. */
    public static KafkaConsumer<byte[], byte[]> create(Map<String, String> options) {
        Map<String, String> properties = KafkaOptionsResolver.materializeSecrets(options);
        properties.remove("acks");
        properties.remove("enable.idempotence");
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        properties.putIfAbsent(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        return new KafkaConsumer<>(KafkaOptionsResolver.toKafkaProperties(properties));
    }

    /** Beginning offsets of all partitions of a topic. */
    public static Map<Integer, Long> beginningOffsets(KafkaConsumer<?, ?> consumer, String topic) {
        List<TopicPartition> partitions = partitions(consumer, topic);
        Map<TopicPartition, Long> offsets = consumer.beginningOffsets(partitions, METADATA_TIMEOUT);
        return toPartitionMap(offsets);
    }

    /** End offsets of all partitions of a topic. The end offset is exclusive. */
    public static Map<Integer, Long> endOffsets(KafkaConsumer<?, ?> consumer, String topic) {
        List<TopicPartition> partitions = partitions(consumer, topic);
        Map<TopicPartition, Long> offsets = consumer.endOffsets(partitions, METADATA_TIMEOUT);
        return toPartitionMap(offsets);
    }

    /** Partitions of a topic, resolved with a bounded metadata request. */
    public static List<TopicPartition> topicPartitions(KafkaConsumer<?, ?> consumer, String topic) {
        return partitions(consumer, topic);
    }

    /**
     * First offset of each partition whose broker timestamp is greater than or equal to the requested
     * time. A {@code null} value means that the partition has no such record.
     */
    public static Map<TopicPartition, Long> offsetsForTimes(
            KafkaConsumer<?, ?> consumer, Map<TopicPartition, Long> timestamps) {
        Map<TopicPartition, OffsetAndTimestamp> found = consumer.offsetsForTimes(timestamps, METADATA_TIMEOUT);
        Map<TopicPartition, Long> result = new HashMap<>();
        timestamps.keySet().forEach(tp -> {
            OffsetAndTimestamp value = found == null ? null : found.get(tp);
            result.put(tp, value == null ? null : value.offset());
        });
        return result;
    }

    private static List<TopicPartition> partitions(KafkaConsumer<?, ?> consumer, String topic) {
        List<org.apache.kafka.common.PartitionInfo> info =
                consumer.partitionsFor(topic, METADATA_TIMEOUT);
        if (info == null || info.isEmpty()) {
            LOG.warn("No partitions found for Kafka topic {}", topic);
            return new ArrayList<>();
        }
        List<TopicPartition> result = new ArrayList<>(info.size());
        info.forEach(partition -> result.add(new TopicPartition(topic, partition.partition())));
        return result;
    }

    private static Map<Integer, Long> toPartitionMap(Map<TopicPartition, Long> offsets) {
        Map<Integer, Long> result = new HashMap<>();
        offsets.forEach((topicPartition, offset) -> result.put(topicPartition.partition(), offset == null ? 0L : offset));
        return result;
    }

    /**
     * Resolve a symbolic offset into explicit per-partition offsets.
     * Explicit offsets are checked against the known partitions of the topic.
     */
    public static Map<Integer, Long> resolveOffsets(KafkaOffset offset, String topic,
                                                    Map<Integer, Long> fallback,
                                                    KafkaConsumer<?, ?> consumer) {
        if (offset == null || offset.isEarliest()) {
            return beginningOffsets(consumer, topic);
        }
        if (offset.isLatest()) {
            return endOffsets(consumer, topic);
        }
        Set<Integer> knownPartitions = new HashSet<>(beginningOffsets(consumer, topic).keySet());
        Map<Integer, Long> result = new HashMap<>(offset.offsets());
        if (result.isEmpty()) {
            return new HashMap<>(fallback);
        }
        result.keySet().removeIf(partition -> !knownPartitions.contains(partition));
        knownPartitions.stream()
                .filter(partition -> !result.containsKey(partition))
                .forEach(partition -> result.put(partition, fallback.getOrDefault(partition, 0L)));
        return result;
    }
}
