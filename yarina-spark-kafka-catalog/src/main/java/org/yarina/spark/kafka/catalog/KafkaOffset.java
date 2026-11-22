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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.spark.sql.connector.read.streaming.Offset;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Spark streaming offset for a Kafka topic.
 *
 * <p>Two representations are supported: symbolic ({@code earliest}/{@code latest}) and an explicit
 * offset per partition, serialized as {@code {"topic":{"0":123,"1":456}}}. The end offset is
 * exclusive, as in the Kafka consumer API.
 */
public final class KafkaOffset extends Offset {

    public static final String EARLIEST = "earliest";
    public static final String LATEST = "latest";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String topic;
    private final TreeMap<Integer, Long> offsets;
    private final String symbolic;

    /** Create an offset map for a topic. */
    public KafkaOffset(String topic, Map<Integer, Long> offsets) {
        this.topic = topic;
        this.offsets = new TreeMap<>();
        if (offsets != null) {
            offsets.forEach((partition, offset) -> this.offsets.put(partition, Math.max(0L, offset)));
        }
        this.symbolic = null;
    }

    private KafkaOffset(String symbolic) {
        this.topic = null;
        this.offsets = new TreeMap<>();
        this.symbolic = symbolic;
    }

    public static KafkaOffset earliest() {
        return new KafkaOffset(EARLIEST);
    }

    public static KafkaOffset latest() {
        return new KafkaOffset(LATEST);
    }

    /** Parse a checkpoint offset (JSON object or quoted/unquoted symbolic value). */
    public static KafkaOffset fromJson(String json) {
        return fromJson(json, null);
    }

    /** Parse an offset, using {@code defaultTopic} when the JSON does not contain a topic name. */
    public static KafkaOffset fromJson(String json, String defaultTopic) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("Kafka offset JSON is empty");
        }
        String trimmed = json.trim();
        try {
            JsonNode root = MAPPER.readTree(trimmed);
            if (root.isTextual()) {
                return symbolic(root.asText());
            }
            if (root.isObject()) {
                String topicName = defaultTopic;
                JsonNode partitions = root;
                if (root.size() == 1 && root.fields().hasNext()) {
                    Map.Entry<String, JsonNode> entry = root.fields().next();
                    if (entry.getValue().isObject()) {
                        topicName = entry.getKey();
                        partitions = entry.getValue();
                    }
                }
                Map<Integer, Long> values = new TreeMap<>();
                partitions.fields().forEachRemaining(entry -> {
                    int partition = Integer.parseInt(entry.getKey());
                    long offset = entry.getValue().asLong();
                    values.put(partition, Math.max(0L, offset));
                });
                return new KafkaOffset(topicName, values);
            }
        } catch (IOException e) {
            // Accept the plain (non-JSON) symbolic values Spark may write for custom offsets.
            try {
                return symbolic(trimmed);
            } catch (IllegalArgumentException ignored) {
                throw new UncheckedIOException("Cannot parse Kafka offset: " + json, e);
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid partition number in Kafka offset: " + json, e);
        }
        return symbolic(trimmed);
    }

    private static KafkaOffset symbolic(String value) {
        String normalized = value.trim().replace("\"", "").toLowerCase(java.util.Locale.ROOT);
        if (EARLIEST.equals(normalized) || LATEST.equals(normalized)) {
            return new KafkaOffset(normalized);
        }
        throw new IllegalArgumentException("Unsupported symbolic Kafka offset: " + value);
    }

    /**
     * Limit {@code to} to at most {@code maxOffsets} new records relative to {@code from}.
     * Partitions are processed in ascending order; offsets are never moved backwards.
     */
    public static KafkaOffset cap(KafkaOffset from, KafkaOffset to, long maxOffsets) {
        if (to == null || to.isSymbolic() || from == null || from.isSymbolic() || maxOffsets <= 0) {
            return to;
        }
        long remaining = maxOffsets;
        Map<Integer, Long> capped = new TreeMap<>();
        for (Map.Entry<Integer, Long> entry : to.offsets.entrySet()) {
            int partition = entry.getKey();
            long start = from.offsets.getOrDefault(partition, 0L);
            long end = entry.getValue();
            long delta = Math.max(0L, end - start);
            long take = Math.min(delta, remaining);
            capped.put(partition, start + take);
            remaining -= take;
            if (remaining <= 0) {
                // Keep the remaining partitions at their start values.
                to.offsets.keySet().stream()
                        .filter(p -> p > partition)
                        .forEach(p -> capped.put(p, from.offsets.getOrDefault(p, 0L)));
                break;
            }
        }
        return new KafkaOffset(to.topic, capped);
    }

    public boolean isSymbolic() {
        return symbolic != null;
    }

    public boolean isEarliest() {
        return EARLIEST.equals(symbolic);
    }

    public boolean isLatest() {
        return LATEST.equals(symbolic);
    }

    public String topic() {
        return topic;
    }

    public Map<Integer, Long> offsets() {
        return Collections.unmodifiableMap(offsets);
    }

    public long offsetOf(int partition) {
        return offsets.getOrDefault(partition, 0L);
    }

    public boolean isEmpty() {
        return !isSymbolic() && offsets.isEmpty();
    }

    @Override
    public String json() {
        if (symbolic != null) {
            return "\"" + symbolic + "\"";
        }
        StringBuilder builder = new StringBuilder("{");
        if (topic != null) {
            builder.append('"').append(topic).append("\":{");
        }
        boolean first = true;
        for (Map.Entry<Integer, Long> entry : offsets.entrySet()) {
            if (!first) {
                builder.append(',');
            }
            first = false;
            builder.append('"').append(entry.getKey()).append("\":").append(entry.getValue());
        }
        if (topic != null) {
            builder.append('}');
        }
        return builder.append('}').toString();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof KafkaOffset that)) {
            return false;
        }
        return Objects.equals(topic, that.topic)
                && Objects.equals(symbolic, that.symbolic)
                && offsets.equals(that.offsets);
    }

    @Override
    public int hashCode() {
        return Objects.hash(topic, symbolic, offsets);
    }

    @Override
    public String toString() {
        return json();
    }
}
