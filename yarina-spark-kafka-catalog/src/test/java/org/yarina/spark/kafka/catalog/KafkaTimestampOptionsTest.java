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

import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for the batch-only broker-time option contract. */
class KafkaTimestampOptionsTest {

    @Test
    void acceptsIsoWithOffsetAndEpochMilliseconds() {
        long expected = OffsetDateTime.parse("2026-01-01T00:00:00+00:00").toInstant().toEpochMilli();

        KafkaTimestampOptions iso = KafkaTimestampOptions.resolve(Map.of(
                KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, "2026-01-01T00:00:00+00:00",
                KafkaOptionsResolver.OPT_ENDING_TIMESTAMP, "2026-01-02T00:00:00Z"));
        assertTrue(iso.hasStarting());
        assertTrue(iso.hasEnding());
        assertEquals(expected, iso.startingTimestampMs());

        KafkaTimestampOptions epoch = KafkaTimestampOptions.resolve(Map.of(
                KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, Long.toString(expected),
                KafkaOptionsResolver.OPT_ENDING_TIMESTAMP, Long.toString(expected + 1000)));
        assertEquals(expected, epoch.startingTimestampMs());
        assertEquals(expected + 1000, epoch.endingTimestampMs());
    }

    @Test
    void offsetTimezoneIsNormalizedToUtc() {
        long expected = OffsetDateTime.parse("2026-01-01T00:00:00Z").toInstant().toEpochMilli();
        KafkaTimestampOptions options = KafkaTimestampOptions.resolve(
                Map.of(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, "2026-01-01T03:00:00+03:00"));
        assertEquals(expected, options.startingTimestampMs());
    }

    @Test
    void emptyOptionsMeanNoTimeIndex() {
        assertTrue(KafkaTimestampOptions.resolve(Map.of()).isEmpty());
        assertTrue(KafkaTimestampOptions.resolve(Map.of(
                KafkaOptionsResolver.OPT_STARTING_OFFSETS, "earliest")).isEmpty());
    }

    @Test
    void onlyOneBoundIsAllowed() {
        KafkaTimestampOptions start = KafkaTimestampOptions.resolve(
                Map.of(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, "2026-01-01T00:00:00Z"));
        assertTrue(start.hasStarting());
        assertFalse(start.hasEnding());

        KafkaTimestampOptions end = KafkaTimestampOptions.resolve(
                Map.of(KafkaOptionsResolver.OPT_ENDING_TIMESTAMP, "1000"));
        assertFalse(end.hasStarting());
        assertTrue(end.hasEnding());
    }

    @Test
    void explicitOffsetConflictsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> KafkaTimestampOptions.resolve(Map.of(
                KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, "1000",
                KafkaOptionsResolver.OPT_STARTING_OFFSETS, "42")));
        assertThrows(IllegalArgumentException.class, () -> KafkaTimestampOptions.resolve(Map.of(
                KafkaOptionsResolver.OPT_ENDING_TIMESTAMP, "2000",
                KafkaOptionsResolver.OPT_ENDING_OFFSETS, "42")));
        assertThrows(IllegalArgumentException.class, () -> KafkaTimestampOptions.resolve(Map.of(
                KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, "1000",
                KafkaOptionsResolver.OPT_STARTING_OFFSETS, "latest")));
    }

    @Test
    void implicitDefaultsAreCompatible() {
        Map<String, String> options = new HashMap<>();
        options.put(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, "1000");
        options.put(KafkaOptionsResolver.OPT_STARTING_OFFSETS, "earliest");
        options.put(KafkaOptionsResolver.OPT_ENDING_TIMESTAMP, "2000");
        options.put(KafkaOptionsResolver.OPT_ENDING_OFFSETS, "latest");
        assertFalse(KafkaTimestampOptions.resolve(options).isEmpty());
    }

    @Test
    void reversedRangeIsRejectedAndEqualBoundsAreEmptySegment() {
        assertThrows(IllegalArgumentException.class, () -> KafkaTimestampOptions.resolve(Map.of(
                KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, "2000",
                KafkaOptionsResolver.OPT_ENDING_TIMESTAMP, "1000")));
        KafkaTimestampOptions equal = KafkaTimestampOptions.resolve(Map.of(
                KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, "1000",
                KafkaOptionsResolver.OPT_ENDING_TIMESTAMP, "1000"));
        assertEquals(equal.startingTimestampMs(), equal.endingTimestampMs());
    }

    @Test
    void invalidValuesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> KafkaTimestampOptions.resolve(
                Map.of(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP, "not-a-date")));
    }
}
