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
import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.util.ArrayBasedMapData;
import org.apache.spark.sql.catalyst.util.GenericArrayData;
import org.apache.spark.sql.types.ArrayType;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.MapType;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;
import org.apache.spark.unsafe.types.UTF8String;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Iterator;
import java.util.Map;

/**
 * Parses a Kafka JSON value into a Spark {@code InternalRow} following the dataset schema.
 * Used by the batch and micro-batch readers.
 */
public final class KafkaRowDeserializer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private KafkaRowDeserializer() {
    }

    /** Deserialize Kafka message bytes into an internal row with the given schema. */
    public static InternalRow deserialize(byte[] value, StructType schema) {
        return deserialize(value, schema, null, null, null);
    }

    /**
     * Deserialize Kafka message bytes and fill the synthetic broker columns.
     *
     * @param brokerTimestampMillis {@code ConsumerRecord.timestamp()} in milliseconds; negative or
     *                              {@code null} means no broker timestamp (the column is then null)
     * @param offset                {@code ConsumerRecord.offset()}
     * @param valueSize             byte length of {@code ConsumerRecord.value()} (0 when null)
     */
    public static InternalRow deserialize(byte[] value, StructType schema,
                                          Long brokerTimestampMillis, Long offset, Long valueSize) {
        if (value == null || value.length == 0) {
            throw new IllegalArgumentException("Kafka value is empty; cannot build a row");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(value);
        } catch (IOException e) {
            throw new UncheckedIOException("Kafka value is not valid JSON", e);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Kafka value must be a JSON object to match the dataset schema");
        }

        Object[] values = new Object[schema.fields().length];
        StructField[] fields = schema.fields();
        for (int i = 0; i < fields.length; i++) {
            StructField field = fields[i];
            if (KafkaTableSchema.isSyntheticField(field)
                    || KafkaTableSchema.isSyntheticColumnName(field.name())) {
                values[i] = syntheticValue(field, brokerTimestampMillis, offset, valueSize);
                continue;
            }
            JsonNode node = root.get(field.name());
            if (node == null || node.isNull()) {
                if (!field.nullable()) {
                    throw new IllegalArgumentException(
                            "Non-nullable column '" + field.name() + "' is null in a Kafka value");
                }
                values[i] = null;
                continue;
            }
            values[i] = convert(node, field.dataType(), field.name());
        }
        return new GenericInternalRow(values);
    }

    /** Internal Spark representation of a broker metadata column (never read from the JSON value). */
    private static Object syntheticValue(StructField field, Long brokerTimestampMillis,
                                         Long offset, Long valueSize) {
        if (KafkaTableSchema.COLUMN_TIMESTAMP.equalsIgnoreCase(field.name())) {
            // Kafka uses -1 (and -2 for some record types) when no broker timestamp is available.
            return brokerTimestampMillis == null || brokerTimestampMillis < 0
                    ? null : brokerTimestampMillis * 1000L;
        }
        if (KafkaTableSchema.COLUMN_OFFSET.equalsIgnoreCase(field.name())) {
            return offset;
        }
        if (KafkaTableSchema.COLUMN_VALUE_SIZE.equalsIgnoreCase(field.name())) {
            return valueSize;
        }
        throw new IllegalArgumentException("Unknown synthetic Kafka column '" + field.name() + "'");
    }

    /** Convert a JSON node to the internal representation of a Spark data type. */
    public static Object convert(JsonNode node, DataType type, String fieldName) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (type == DataTypes.StringType) {
            return UTF8String.fromString(node.isTextual() ? node.asText() : node.toString());
        }
        if (type == DataTypes.IntegerType) {
            return node.asInt();
        }
        if (type == DataTypes.LongType) {
            return node.asLong();
        }
        if (type == DataTypes.ShortType) {
            return (short) node.asInt();
        }
        if (type == DataTypes.ByteType) {
            return (byte) node.asInt();
        }
        if (type == DataTypes.BooleanType) {
            return node.asBoolean();
        }
        if (type == DataTypes.FloatType) {
            return (float) node.asDouble();
        }
        if (type == DataTypes.DoubleType) {
            return node.asDouble();
        }
        if (type == DataTypes.TimestampType) {
            return parseTimestamp(node, fieldName);
        }
        if (type == DataTypes.DateType) {
            return (int) LocalDate.parse(node.asText()).toEpochDay();
        }
        if (type == DataTypes.BinaryType) {
            return Base64.getDecoder().decode(node.asText());
        }
        if (type instanceof DecimalType decimalType) {
            BigDecimal value = new BigDecimal(node.isTextual() ? node.asText() : node.asText());
            return Decimal.apply(value.setScale(decimalType.scale(), RoundingMode.HALF_UP),
                    decimalType.precision(), decimalType.scale());
        }
        if (type instanceof MapType mapType) {
            JsonNode object = node.isTextual() ? parseJsonText(node.asText(), fieldName) : node;
            if (!object.isObject()) {
                throw new IllegalArgumentException("Column '" + fieldName + "' must be a JSON object (map)");
            }
            Object[] keys = new Object[object.size()];
            Object[] values = new Object[object.size()];
            int index = 0;
            Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                keys[index] = UTF8String.fromString(entry.getKey());
                values[index] = convert(entry.getValue(), mapType.valueType(), fieldName + "." + entry.getKey());
                index++;
            }
            return new ArrayBasedMapData(new GenericArrayData(keys), new GenericArrayData(values));
        }
        if (type instanceof ArrayType arrayType) {
            if (!node.isArray()) {
                throw new IllegalArgumentException("Column '" + fieldName + "' must be a JSON array");
            }
            Object[] values = new Object[node.size()];
            for (int i = 0; i < node.size(); i++) {
                values[i] = convert(node.get(i), arrayType.elementType(), fieldName + "[" + i + "]");
            }
            return new GenericArrayData(values);
        }
        if (type instanceof StructType structType) {
            JsonNode object = node.isTextual() ? parseJsonText(node.asText(), fieldName) : node;
            if (!object.isObject()) {
                throw new IllegalArgumentException("Column '" + fieldName + "' must be a JSON object (struct)");
            }
            Object[] values = new Object[structType.fields().length];
            StructField[] fields = structType.fields();
            for (int i = 0; i < fields.length; i++) {
                JsonNode child = object.get(fields[i].name());
                values[i] = child == null || child.isNull()
                        ? null : convert(child, fields[i].dataType(), fields[i].name());
            }
            return new GenericInternalRow(values);
        }
        throw new IllegalArgumentException("Unsupported type " + type + " for column '" + fieldName + "'");
    }

    private static long parseTimestamp(JsonNode node, String fieldName) {
        if (node.isNumber()) {
            long value = node.asLong();
            // A common convention is epoch millis; values this large are already microseconds.
            return Math.abs(value) > 100_000_000_000_000L ? value : value * 1000L;
        }
        String text = node.asText();
        try {
            return Instant.parse(text).toEpochMilli() * 1000L;
        } catch (RuntimeException ignored) {
            try {
                return LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli() * 1000L;
            } catch (RuntimeException e) {
                throw new IllegalArgumentException(
                        "Column '" + fieldName + "' is not a valid timestamp: " + text, e);
            }
        }
    }

    private static JsonNode parseJsonText(String text, String fieldName) {
        try {
            return MAPPER.readTree(text);
        } catch (IOException e) {
            throw new UncheckedIOException("Column '" + fieldName + "' contains invalid nested JSON", e);
        }
    }
}
