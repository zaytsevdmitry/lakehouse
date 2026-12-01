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

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Map;

/**
 * Parsed broker-time bounds of a <em>batch</em> read.
 *
 * <p>{@code startingTimestamp} is inclusive, {@code endingTimestamp} is exclusive, both are resolved
 * by {@link KafkaOffsetResolver} through {@code KafkaConsumer.offsetsForTimes}. Values may be ISO-8601
 * strings with an offset (for example {@code 2026-01-01T00:00:00+00:00}) or epoch milliseconds.
 *
 * <p>A timestamp bound may not be combined with an explicitly different offset bound: silently
 * preferring one of them would change which records are read. The implicit defaults
 * ({@code startingOffsets=earliest}, {@code endingOffsets=latest}) are compatible.
 */
public final class KafkaTimestampOptions {

    private final Long startingTimestampMs;
    private final Long endingTimestampMs;

    private KafkaTimestampOptions(Long startingTimestampMs, Long endingTimestampMs) {
        this.startingTimestampMs = startingTimestampMs;
        this.endingTimestampMs = endingTimestampMs;
    }

    /** Parse and validate the timestamp options, throwing {@link IllegalArgumentException} on errors. */
    public static KafkaTimestampOptions resolve(Map<String, String> options) {
        String starting = KafkaOptionsResolver.option(options, KafkaOptionsResolver.OPT_STARTING_TIMESTAMP);
        String ending = KafkaOptionsResolver.option(options, KafkaOptionsResolver.OPT_ENDING_TIMESTAMP);
        Long startMs = parse(starting, KafkaOptionsResolver.OPT_STARTING_TIMESTAMP);
        Long endMs = parse(ending, KafkaOptionsResolver.OPT_ENDING_TIMESTAMP);

        if (startMs != null) {
            String startingOffsets = KafkaOptionsResolver.option(options, KafkaOptionsResolver.OPT_STARTING_OFFSETS);
            if (startingOffsets != null && !startingOffsets.isBlank()
                    && !KafkaOffset.EARLIEST.equalsIgnoreCase(startingOffsets.trim())) {
                throw new IllegalArgumentException(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP
                        + " cannot be combined with " + KafkaOptionsResolver.OPT_STARTING_OFFSETS
                        + "=" + startingOffsets.trim() + "; remove the offset option or use 'earliest'");
            }
        }
        if (endMs != null) {
            String endingOffsets = KafkaOptionsResolver.option(options, KafkaOptionsResolver.OPT_ENDING_OFFSETS);
            if (endingOffsets != null && !endingOffsets.isBlank()
                    && !KafkaOffset.LATEST.equalsIgnoreCase(endingOffsets.trim())) {
                throw new IllegalArgumentException(KafkaOptionsResolver.OPT_ENDING_TIMESTAMP
                        + " cannot be combined with " + KafkaOptionsResolver.OPT_ENDING_OFFSETS
                        + "=" + endingOffsets.trim() + "; remove the offset option or use 'latest'");
            }
        }
        if (startMs != null && endMs != null && startMs > endMs) {
            throw new IllegalArgumentException(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP
                    + " (" + startMs + ") must not be after " + KafkaOptionsResolver.OPT_ENDING_TIMESTAMP
                    + " (" + endMs + ")");
        }
        return new KafkaTimestampOptions(startMs, endMs);
    }

    private static Long parse(String value, String option) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.trim();
        try {
            return OffsetDateTime.parse(text).toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // Epoch milliseconds are accepted as a second representation.
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid " + option + "='" + value
                    + "': expected ISO-8601 with offset or epoch milliseconds", e);
        }
    }

    public boolean isEmpty() {
        return startingTimestampMs == null && endingTimestampMs == null;
    }

    public boolean hasStarting() {
        return startingTimestampMs != null;
    }

    public boolean hasEnding() {
        return endingTimestampMs != null;
    }

    /** Inclusive lower bound in epoch milliseconds, or {@code null} when not configured. */
    public Long startingTimestampMs() {
        return startingTimestampMs;
    }

    /** Exclusive upper bound in epoch milliseconds, or {@code null} when not configured. */
    public Long endingTimestampMs() {
        return endingTimestampMs;
    }

    @Override
    public String toString() {
        return "KafkaTimestampOptions(start=" + startingTimestampMs + ", end=" + endingTimestampMs + ")";
    }
}
