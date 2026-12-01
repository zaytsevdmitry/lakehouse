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
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Resolves per-partition offset ranges from broker-time bounds using {@code offsetsForTimes}.
 *
 * <p>Both bounds are inclusive in the Kafka API (first offset with {@code timestamp >= value}), so the
 * upper bound is the <em>exclusive</em> end of the segment: {@code [startOffset, endOffset)}.
 * A {@code null} result for the lower bound means that the partition has no data after the start and
 * is skipped; a {@code null} result for the upper bound means that all records up to the current log
 * end are included. Empty segments never produce an {@link KafkaPartition}.
 */
public final class KafkaOffsetResolver {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaOffsetResolver.class);

    /** A non-empty half-open range of one topic partition. */
    public record Segment(int partition, long startOffset, long endOffset) {
    }

    private KafkaOffsetResolver() {
    }

    /**
     * Resolve all non-empty segments of one topic. The consumer is owned by the caller and is closed
     * by the caller after this method returns.
     */
    public static List<Segment> resolve(
            String topic, KafkaConsumer<byte[], byte[]> consumer, KafkaTimestampOptions timestamps) {
        List<TopicPartition> partitions = KafkaConsumerFactory.topicPartitions(consumer, topic);
        Map<Integer, Long> beginning = KafkaConsumerFactory.beginningOffsets(consumer, topic);
        Map<Integer, Long> latest = KafkaConsumerFactory.endOffsets(consumer, topic);

        Map<TopicPartition, Long> startRequests = new HashMap<>();
        Map<TopicPartition, Long> endRequests = new HashMap<>();
        if (timestamps.hasStarting()) {
            partitions.forEach(tp -> startRequests.put(tp, timestamps.startingTimestampMs()));
        }
        if (timestamps.hasEnding()) {
            partitions.forEach(tp -> endRequests.put(tp, timestamps.endingTimestampMs()));
        }
        Map<TopicPartition, Long> startByTime = startRequests.isEmpty()
                ? Map.of() : KafkaConsumerFactory.offsetsForTimes(consumer, startRequests);
        Map<TopicPartition, Long> endByTime = endRequests.isEmpty()
                ? Map.of() : KafkaConsumerFactory.offsetsForTimes(consumer, endRequests);

        if (timestamps.hasStarting() && !partitions.isEmpty()
                && startByTime.values().stream().allMatch(Objects::isNull)) {
            LOG.warn("No Kafka message of topic {} has broker timestamp >= {} ({}); "
                    + "messages must carry a timestamp for offsetsForTimes to work",
                    topic, timestamps.startingTimestampMs(), timestamps);
        }

        List<Segment> segments = new ArrayList<>();
        int skipped = 0;
        long totalOffsets = 0;
        for (TopicPartition tp : partitions) {
            int partition = tp.partition();
            Long fromByTime = startByTime.get(tp);
            if (timestamps.hasStarting() && fromByTime == null) {
                skipped++;
                continue;
            }
            long from = timestamps.hasStarting() ? fromByTime : beginning.getOrDefault(partition, 0L);
            Long toByTime = endByTime.get(tp);
            long to = timestamps.hasEnding()
                    ? (toByTime == null ? latest.getOrDefault(partition, from) : toByTime)
                    : latest.getOrDefault(partition, from);
            if (from >= to) {
                skipped++;
                continue;
            }
            LOG.debug("Kafka time-index topic={} partition={} startOffset={} endOffset={} startTs={} endTs={}",
                    topic, partition, from, to,
                    timestamps.hasStarting() ? timestamps.startingTimestampMs() : "earliest",
                    timestamps.hasEnding() ? timestamps.endingTimestampMs() : "latest");
            segments.add(new Segment(partition, from, to));
            totalOffsets += to - from;
        }
        LOG.info("Kafka time-index topic={} segments={} skippedPartitions={} totalOffsets={} bounds={}",
                topic, segments.size(), skipped, totalOffsets, timestamps);
        return segments;
    }
}
