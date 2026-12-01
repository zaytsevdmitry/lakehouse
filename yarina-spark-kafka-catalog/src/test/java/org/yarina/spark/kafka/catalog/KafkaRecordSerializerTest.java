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
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.util.ArrayBasedMapData;
import org.apache.spark.sql.catalyst.util.GenericArrayData;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.Metadata;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;
import org.apache.spark.unsafe.types.UTF8String;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KafkaRecordSerializerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void serializesKeyAndValueFromRow() throws IOException {
        StructType schema = schema();
        GenericInternalRow row = new GenericInternalRow(new Object[]{
                UTF8String.fromString("user-1"),
                42,
                null,
                map("color", "blue")
        });

        ProducerRecord<byte[], byte[]> record =
                KafkaRecordSerializer.serialize(row, schema, "orders", "uid");

        assertEquals("orders", record.topic());
        assertEquals("user-1", new String(record.key(), StandardCharsets.UTF_8));
        JsonNode value = MAPPER.readTree(record.value());
        assertEquals("user-1", value.get("uid").asText());
        assertEquals(42, value.get("amount").asInt());
        assertTrueNull(value.get("note"));
        assertEquals("blue", value.get("attributes").get("color").asText());
    }

    @Test
    void nullKeyWhenKeyColumnIsNotConfigured() throws IOException {
        GenericInternalRow row = new GenericInternalRow(new Object[]{
                UTF8String.fromString("user-1"), 42, null, map("color", "blue")});

        ProducerRecord<byte[], byte[]> record =
                KafkaRecordSerializer.serialize(row, schema(), "orders", null);

        assertNull(record.key());
        assertEquals(42, MAPPER.readTree(record.value()).get("amount").asInt());
    }

    @Test
    void rejectsNullInNonNullableColumn() {
        GenericInternalRow row = new GenericInternalRow(new Object[]{
                UTF8String.fromString("user-1"), null, null, map("color", "blue")});

        assertThrows(IllegalArgumentException.class,
                () -> KafkaRecordSerializer.serialize(row, schema(), "orders", "uid"));
    }

    @Test
    void rejectsAvroInTheMvp() {
        GenericInternalRow row = new GenericInternalRow(new Object[]{
                UTF8String.fromString("user-1"), 42, null, map("color", "blue")});

        assertThrows(UnsupportedOperationException.class,
                () -> KafkaRecordSerializer.serialize(row, schema(), "orders", "uid", "avro"));
    }

    @Test
    void excludesSyntheticColumnsWhenWritingSelectStarRows() throws IOException {
        StructType augmented = KafkaTableSchema.withBrokerColumns(schema());
        GenericInternalRow row = new GenericInternalRow(new Object[]{
                UTF8String.fromString("user-1"), 42, null, map("color", "blue"),
                1_700_000_000_123L * 1000L, 17L, 128L});

        ProducerRecord<byte[], byte[]> record = KafkaRecordSerializer.serialize(
                row, augmented, "orders", "uid", "json",
                KafkaTableSchema.columnsToExclude(augmented));

        JsonNode value = MAPPER.readTree(record.value());
        assertEquals(4, value.size());
        assertEquals("user-1", value.get("uid").asText());
        assertEquals(42, value.get("amount").asInt());
        assertFalse(value.has(KafkaTableSchema.COLUMN_TIMESTAMP));
        assertFalse(value.has(KafkaTableSchema.COLUMN_OFFSET));
        assertFalse(value.has(KafkaTableSchema.COLUMN_VALUE_SIZE));
    }

    @Test
    void existingSerializeOverloadAlsoSkipsMarkedSyntheticColumns() throws IOException {
        StructType augmented = KafkaTableSchema.withBrokerColumns(schema());
        GenericInternalRow row = new GenericInternalRow(new Object[]{
                UTF8String.fromString("user-1"), 42, null, map("color", "blue"),
                1_700_000_000_123L * 1000L, 17L, 128L});

        JsonNode value = MAPPER.readTree(
                KafkaRecordSerializer.serialize(row, augmented, "orders", "uid").value());

        assertEquals(4, value.size());
        assertFalse(value.has(KafkaTableSchema.COLUMN_TIMESTAMP));
    }

    @Test
    void rejectsSyntheticKeyColumn() {
        StructType augmented = KafkaTableSchema.withBrokerColumns(schema());
        GenericInternalRow row = new GenericInternalRow(new Object[]{
                UTF8String.fromString("user-1"), 42, null, map("color", "blue"),
                1_700_000_000_123L * 1000L, 17L, 128L});

        for (String synthetic : KafkaTableSchema.SYNTHETIC_COLUMN_NAMES) {
            assertThrows(IllegalArgumentException.class, () -> KafkaRecordSerializer.serialize(
                    row, augmented, "orders", synthetic, "json",
                    KafkaTableSchema.columnsToExclude(augmented)));
        }
    }

    @Test
    void toMapPreservesOriginalRowIndicesForExcludedColumns() {
        StructType schema = new StructType(new StructField[]{
                new StructField("uid", DataTypes.StringType, false, Metadata.empty()),
                new StructField(KafkaTableSchema.COLUMN_TIMESTAMP, DataTypes.TimestampType, true, Metadata.empty()),
                new StructField("amount", DataTypes.IntegerType, false, Metadata.empty())
        });
        GenericInternalRow row = new GenericInternalRow(new Object[]{
                UTF8String.fromString("user-1"), 1_700_000_000_000_000L, 42});

        java.util.Map<String, Object> value = KafkaRecordSerializer.toMap(
                row, schema, Set.of(KafkaTableSchema.COLUMN_TIMESTAMP));

        assertEquals(2, value.size());
        assertEquals("user-1", value.get("uid"));
        assertEquals(42, value.get("amount"));
    }

    @Test
    void deserializesJsonIntoTheSameRowValues() {
        byte[] json = ("{\"uid\":\"u2\",\"amount\":7,\"note\":null,\"price\":12.30,"
                + "\"created\":\"2024-01-01T00:00:00Z\",\"attributes\":{\"k\":\"v\"}}")
                .getBytes(StandardCharsets.UTF_8);

        org.apache.spark.sql.catalyst.InternalRow row = KafkaRowDeserializer.deserialize(json, fullSchema());

        assertEquals("u2", row.getUTF8String(0).toString());
        assertEquals(7, row.getInt(1));
        assertTrue(row.isNullAt(2));
        assertEquals(0, row.getDecimal(3, 12, 2).toJavaBigDecimal().compareTo(new java.math.BigDecimal("12.30")));
        assertTrue(row.getLong(4) > 0);
        assertEquals("v", row.getMap(5).valueArray().getUTF8String(0).toString());
    }

    private static void assertTrueNull(JsonNode node) {
        assertTrue(node.isNull());
    }

    private static ArrayBasedMapData map(String key, String value) {
        return new ArrayBasedMapData(
                new GenericArrayData(new Object[]{UTF8String.fromString(key)}),
                new GenericArrayData(new Object[]{UTF8String.fromString(value)}));
    }

    private static StructType schema() {
        return new StructType(new StructField[]{
                new StructField("uid", DataTypes.StringType, false, Metadata.empty()),
                new StructField("amount", DataTypes.IntegerType, false, Metadata.empty()),
                new StructField("note", DataTypes.StringType, true, Metadata.empty()),
                new StructField("attributes",
                        DataTypes.createMapType(DataTypes.StringType, DataTypes.StringType),
                        false, Metadata.empty())
        });
    }

    private static StructType fullSchema() {
        return new StructType(new StructField[]{
                new StructField("uid", DataTypes.StringType, false, Metadata.empty()),
                new StructField("amount", DataTypes.IntegerType, false, Metadata.empty()),
                new StructField("note", DataTypes.StringType, true, Metadata.empty()),
                new StructField("price", DecimalType.apply(12, 2), false, Metadata.empty()),
                new StructField("created", DataTypes.TimestampType, false, Metadata.empty()),
                new StructField("attributes",
                        DataTypes.createMapType(DataTypes.StringType, DataTypes.StringType),
                        false, Metadata.empty())
        });
    }
}
