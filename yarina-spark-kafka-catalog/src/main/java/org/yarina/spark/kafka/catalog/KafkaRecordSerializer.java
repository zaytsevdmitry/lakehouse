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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.catalyst.util.ArrayData;
import org.apache.spark.sql.catalyst.util.MapData;
import org.apache.spark.sql.types.ArrayType;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.MapType;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Converts a Spark {@link InternalRow} into {@code ProducerRecord<byte[], byte[]>}.
 *
 * <p>The value is a JSON object built from the dataset schema (Avro is out of scope of the MVP).
 * The key is taken from the optional {@code key.column} option; without it the key is {@code null}.
 * Nullable null fields are written as JSON {@code null}; a null in a non-nullable column is an error.
 */
public final class KafkaRecordSerializer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private KafkaRecordSerializer() {
    }

    /** Serialize a row for a topic. */
    public static ProducerRecord<byte[], byte[]> serialize(InternalRow row, StructType schema,
                                                           String topic, String keyColumn) {
        return serialize(row, schema, topic, keyColumn, "json");
    }

    /**
     * Serialize a row, excluding the given columns (typically synthetic broker columns).
     */
    public static ProducerRecord<byte[], byte[]> serialize(InternalRow row, StructType schema,
                                                           String topic, String keyColumn,
                                                           Set<String> excludedColumns) {
        return serialize(row, schema, topic, keyColumn, "json", excludedColumns);
    }

    /** Serialize a row using the requested value format ({@code json} only in the MVP). */
    public static ProducerRecord<byte[], byte[]> serialize(InternalRow row, StructType schema,
                                                           String topic, String keyColumn,
                                                           String valueFormat) {
        return serialize(row, schema, topic, keyColumn, valueFormat,
                KafkaTableSchema.syntheticColumns(schema));
    }

    /**
     * Serialize a row using the requested value format and an explicit set of columns to exclude
     * from the JSON value. Synthetic broker columns are always excluded, even if the set is empty.
     */
    public static ProducerRecord<byte[], byte[]> serialize(InternalRow row, StructType schema,
                                                           String topic, String keyColumn,
                                                           String valueFormat,
                                                           Set<String> excludedColumns) {
        if (row == null || schema == null) {
            throw new IllegalArgumentException("Row and schema are required to build a Kafka record");
        }
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("Kafka topic is not configured");
        }
        String format = valueFormat == null ? "json" : valueFormat.trim().toLowerCase(Locale.ROOT);
        if (!"json".equals(format)) {
            throw new UnsupportedOperationException(
                    "Value format '" + valueFormat + "' is not supported in the MVP; use 'json'");
        }

        Set<String> excluded = KafkaTableSchema.immutableCaseInsensitiveSet(excludedColumns);
        Map<String, Object> value = toMap(row, schema, excluded);
        byte[] key = null;
        if (keyColumn != null && !keyColumn.isBlank()) {
            if (KafkaTableSchema.isSyntheticColumnName(keyColumn) || excluded.contains(keyColumn)) {
                throw new IllegalArgumentException("key.column '" + keyColumn
                        + "' points to a synthetic/excluded column and cannot be used as a Kafka key");
            }
            int keyIndex = indexOfColumn(schema, keyColumn);
            if (keyIndex < 0) {
                throw new IllegalArgumentException("key.column '" + keyColumn + "' is not in the write schema");
            }
            StructField keyField = schema.fields()[keyIndex];
            if (isExcluded(keyField, excluded)) {
                throw new IllegalArgumentException("key.column '" + keyColumn
                        + "' points to a synthetic/excluded column and cannot be used as a Kafka key");
            }
            Object keyValue = value.get(keyField.name());
            if (keyValue != null) {
                key = (keyValue instanceof String string
                        ? string : String.valueOf(keyValue)).getBytes(StandardCharsets.UTF_8);
            }
        }
        try {
            return new ProducerRecord<>(topic, key, MAPPER.writeValueAsBytes(value));
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException("Cannot serialize a Spark row to JSON", e);
        }
    }

    private static int indexOfColumn(StructType schema, String columnName) {
        StructField[] fields = schema.fields();
        for (int i = 0; i < fields.length; i++) {
            if (fields[i].name().equals(columnName)) {
                return i;
            }
        }
        for (int i = 0; i < fields.length; i++) {
            if (fields[i].name().equalsIgnoreCase(columnName)) {
                return i;
            }
        }
        return -1;
    }

    /** Convert an internal row to a JSON-friendly map, validating non-nullable columns. */
    public static Map<String, Object> toMap(InternalRow row, StructType schema) {
        return toMap(row, schema, KafkaTableSchema.syntheticColumns(schema));
    }

    /**
     * Convert an internal row to a JSON-friendly map, skipping excluded and synthetic columns.
     * Row indices always refer to the original row/schema, independently of skipped fields.
     */
    public static Map<String, Object> toMap(InternalRow row, StructType schema,
                                            Set<String> excludedColumns) {
        Set<String> excluded = KafkaTableSchema.immutableCaseInsensitiveSet(excludedColumns);
        Map<String, Object> result = new LinkedHashMap<>();
        StructField[] fields = schema.fields();
        for (int i = 0; i < fields.length; i++) {
            StructField field = fields[i];
            if (isExcluded(field, excluded)) {
                continue;
            }
            if (row.isNullAt(i)) {
                if (!field.nullable()) {
                    throw new IllegalArgumentException(
                            "Non-nullable column '" + field.name() + "' is null in a Spark row");
                }
                result.put(field.name(), null);
            } else {
                result.put(field.name(), toJsonValue(row, i, field.dataType(), field.name()));
            }
        }
        return result;
    }

    private static boolean isExcluded(StructField field, Set<String> excludedColumns) {
        return excludedColumns.contains(field.name())
                || KafkaTableSchema.isSyntheticField(field)
                || KafkaTableSchema.isSyntheticColumnName(field.name());
    }

    private static Object toJsonValue(InternalRow row, int index, DataType type, String fieldName) {
        if (type == DataTypes.StringType) {
            return row.getUTF8String(index).toString();
        }
        if (type == DataTypes.IntegerType) {
            return row.getInt(index);
        }
        if (type == DataTypes.LongType) {
            return row.getLong(index);
        }
        if (type == DataTypes.ShortType) {
            return row.getShort(index);
        }
        if (type == DataTypes.ByteType) {
            return row.getByte(index);
        }
        if (type == DataTypes.BooleanType) {
            return row.getBoolean(index);
        }
        if (type == DataTypes.FloatType) {
            return row.getFloat(index);
        }
        if (type == DataTypes.DoubleType) {
            return row.getDouble(index);
        }
        if (type == DataTypes.TimestampType) {
            long micros = row.getLong(index);
            return Instant.ofEpochSecond(micros / 1_000_000L,
                    (micros % 1_000_000L) * 1_000L).toString();
        }
        if (type == DataTypes.DateType) {
            return LocalDate.ofEpochDay(row.getInt(index)).toString();
        }
        if (type == DataTypes.BinaryType) {
            return Base64.getEncoder().encodeToString(row.getBinary(index));
        }
        if (type instanceof DecimalType decimalType) {
            return row.getDecimal(index, decimalType.precision(), decimalType.scale()).toJavaBigDecimal();
        }
        if (type instanceof MapType mapType) {
            MapData map = row.getMap(index);
            ArrayData keys = map.keyArray();
            ArrayData values = map.valueArray();
            Map<String, Object> result = new LinkedHashMap<>();
            for (int i = 0; i < map.numElements(); i++) {
                if (keys.isNullAt(i)) {
                    result.put(null, null);
                } else {
                    String key = keys.getUTF8String(i).toString();
                    result.put(key, values.isNullAt(i)
                            ? null : toMapValue(values, i, mapType.valueType(), fieldName + "." + key));
                }
            }
            return result;
        }
        if (type instanceof ArrayType arrayType) {
            ArrayData array = row.getArray(index);
            Object[] result = new Object[array.numElements()];
            for (int i = 0; i < array.numElements(); i++) {
                result[i] = array.isNullAt(i)
                        ? null : toMapValue(array, i, arrayType.elementType(), fieldName + "[" + i + "]");
            }
            return result;
        }
        if (type instanceof StructType structType) {
            return toMap(row.getStruct(index, structType.fields().length), structType);
        }
        return String.valueOf(row.get(index, type));
    }

    private static Object toMapValue(org.apache.spark.sql.catalyst.expressions.SpecializedGetters getters,
                                     int index, DataType type, String fieldName) {
        if (type == DataTypes.StringType) {
            return getters.getUTF8String(index).toString();
        }
        if (type == DataTypes.IntegerType) {
            return getters.getInt(index);
        }
        if (type == DataTypes.LongType) {
            return getters.getLong(index);
        }
        if (type == DataTypes.BooleanType) {
            return getters.getBoolean(index);
        }
        if (type == DataTypes.FloatType) {
            return getters.getFloat(index);
        }
        if (type == DataTypes.DoubleType) {
            return getters.getDouble(index);
        }
        if (type == DataTypes.TimestampType) {
            long micros = getters.getLong(index);
            return Instant.ofEpochSecond(micros / 1_000_000L, (micros % 1_000_000L) * 1_000L).toString();
        }
        if (type instanceof DecimalType decimalType) {
            return getters.getDecimal(index, decimalType.precision(), decimalType.scale()).toJavaBigDecimal();
        }
        if (type instanceof MapType) {
            throw new IllegalArgumentException("Nested maps are not supported for column '" + fieldName + "'");
        }
        return String.valueOf(getters.get(index, type));
    }
}
