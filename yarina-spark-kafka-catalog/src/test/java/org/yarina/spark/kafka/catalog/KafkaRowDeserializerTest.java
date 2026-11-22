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

import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.Metadata;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KafkaRowDeserializerTest {

    private static final byte[] JSON = "{\"uid\":\"u1\",\"amount\":7}"
            .getBytes(StandardCharsets.UTF_8);

    @Test
    void fillsBrokerMetadataColumnsFromRecordMetadata() {
        StructType schema = augmentedSchema();
        long timestampMillis = 1_700_000_000_123L;

        InternalRow row = KafkaRowDeserializer.deserialize(
                JSON, schema, timestampMillis, 42L, 15L);

        assertEquals("u1", row.getUTF8String(0).toString());
        assertEquals(7, row.getInt(1));
        assertEquals(timestampMillis * 1000L, row.getLong(2));
        assertEquals(42L, row.getLong(3));
        assertEquals(15L, row.getLong(4));
    }

    @Test
    void negativeTimestampAndMissingMetadataProduceNulls() {
        StructType schema = augmentedSchema();

        InternalRow noTimestamp = KafkaRowDeserializer.deserialize(JSON, schema, -1L, 3L, 0L);
        assertTrue(noTimestamp.isNullAt(2));
        assertEquals(3L, noTimestamp.getLong(3));
        assertEquals(0L, noTimestamp.getLong(4));

        InternalRow noMetadata = KafkaRowDeserializer.deserialize(JSON, schema);
        assertTrue(noMetadata.isNullAt(2));
        assertTrue(noMetadata.isNullAt(3));
        assertTrue(noMetadata.isNullAt(4));
    }

    private static StructType augmentedSchema() {
        StructType payload = new StructType(new StructField[]{
                new StructField("uid", DataTypes.StringType, false, Metadata.empty()),
                new StructField("amount", DataTypes.IntegerType, false, Metadata.empty())
        });
        return KafkaTableSchema.withBrokerColumns(payload);
    }
}
