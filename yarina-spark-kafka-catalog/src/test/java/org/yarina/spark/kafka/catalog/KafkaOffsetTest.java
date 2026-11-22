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

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KafkaOffsetTest {

    @Test
    void jsonRoundTrip() {
        KafkaOffset offset = new KafkaOffset("orders", Map.of(0, 123L, 1, 456L));
        String json = offset.json();

        assertTrue(json.contains("\"orders\""));
        assertEquals(offset, KafkaOffset.fromJson(json));
        assertEquals(456L, KafkaOffset.fromJson(json).offsetOf(1));
    }

    @Test
    void parsesSymbolicOffsets() {
        assertTrue(KafkaOffset.fromJson("\"earliest\"").isEarliest());
        assertTrue(KafkaOffset.fromJson("latest").isLatest());
        assertThrows(IllegalArgumentException.class, () -> KafkaOffset.fromJson("\"middle\""));
    }

    @Test
    void capsBatchByTotalNumberOfRecords() {
        KafkaOffset start = new KafkaOffset("orders", Map.of(0, 100L, 1, 200L));
        KafkaOffset end = new KafkaOffset("orders", Map.of(0, 110L, 1, 250L));

        KafkaOffset capped = KafkaOffset.cap(start, end, 25);

        assertEquals(110L, capped.offsetOf(0));
        assertEquals(215L, capped.offsetOf(1));
        assertEquals(end, KafkaOffset.cap(start, end, 1000));
        assertFalse(capped.isSymbolic());
    }

    @Test
    void doesNotMoveOffsetsBackwards() {
        KafkaOffset start = new KafkaOffset("orders", Map.of(0, 100L));
        KafkaOffset end = new KafkaOffset("orders", Map.of(0, 90L));

        assertEquals(100L, KafkaOffset.cap(start, end, 10).offsetOf(0));
    }
}
