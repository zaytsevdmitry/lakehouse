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

import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.Metadata;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;
import org.yarina.client.api.dto.configs.dataset.ColumnDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts {@code DataSetDTO.columnSchema} into a Spark {@link StructType}.
 *
 * <p>Supported {@code ColumnDTO.dataType} values (case-insensitive):
 * <ul>
 *   <li>{@code string}, {@code varchar(n)}, {@code char(n)}, {@code text} → {@code StringType};</li>
 *   <li>{@code bigint}, {@code long} → {@code LongType};</li>
 *   <li>{@code int}, {@code integer} → {@code IntegerType};</li>
 *   <li>{@code boolean}, {@code bool} → {@code BooleanType};</li>
 *   <li>{@code timestamp}, {@code datetime} → {@code TimestampType};</li>
 *   <li>{@code decimal}, {@code decimal(p,s)}, {@code numeric(p,s)} → {@code DecimalType};</li>
 *   <li>{@code map}, {@code map<k,v>} → {@code MapType(StringType, StringType)};</li>
 *   <li>{@code double}, {@code float}, {@code date}, {@code binary} → matching Spark types;</li>
 *   <li>{@code json}, {@code struct} → {@code StringType} (raw JSON, see README).</li>
 * </ul>
 *
 * <p>Results are cached by {@code DataSetDTO.keyName}. Use {@link #invalidate(String)} after a
 * configuration change (the catalog itself expires tables by TTL).
 */
public final class KafkaSchemaResolver {

    private static final Pattern DECIMAL_TYPE = Pattern.compile("(?:decimal|numeric|dec)\\s*(?:\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\))?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LENGTH_TYPE = Pattern.compile("(?:varchar|char|string|text)\\s*(?:\\(\\s*\\d+\\s*\\))?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MAP_TYPE = Pattern.compile("map\\s*(?:<[^>]+>)?", Pattern.CASE_INSENSITIVE);

    private static final ConcurrentMap<String, StructType> CACHE = new ConcurrentHashMap<>();

    private KafkaSchemaResolver() {
    }

    /** Resolve the schema of a dataset, using the cache when {@code keyName} is present. */
    public static StructType resolve(DataSetDTO dataSet) {
        if (dataSet == null || dataSet.getColumnSchema() == null) {
            throw new IllegalArgumentException("DataSetDTO with columnSchema is required to infer a Kafka table schema");
        }
        String key = dataSet.getKeyName();
        if (key == null || key.isBlank()) {
            return resolve(dataSet.getColumnSchema());
        }
        return CACHE.computeIfAbsent(key, ignored -> resolve(dataSet.getColumnSchema()));
    }

    /** Resolve a schema from a column list without caching. */
    public static StructType resolve(List<ColumnDTO> columns) {
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("columnSchema is empty; cannot build a Kafka table schema");
        }
        List<StructField> fields = new ArrayList<>(columns.size());
        for (ColumnDTO column : columns) {
            if (column == null || column.getName() == null || column.getName().isBlank()) {
                throw new IllegalArgumentException("columnSchema contains a column without a name");
            }
            fields.add(new StructField(
                    column.getName(),
                    mapDataType(column.getDataType()),
                    column.isNullable(),
                    Metadata.empty()));
        }
        return new StructType(fields.toArray(new StructField[0]));
    }

    /** Drop the cached schema for a dataset key (no-op when absent). */
    public static void invalidate(String dataSetKeyName) {
        if (dataSetKeyName != null) {
            CACHE.remove(dataSetKeyName);
        }
    }

    /** Clear the whole schema cache (mainly for tests). */
    public static void invalidateAll() {
        CACHE.clear();
    }

    /** Map a Yarina type string to a Spark type. */
    public static DataType mapDataType(String yarinaType) {
        if (yarinaType == null || yarinaType.isBlank()) {
            throw new IllegalArgumentException("Column dataType is null or blank");
        }
        String type = yarinaType.trim().toLowerCase(Locale.ROOT);

        if (LENGTH_TYPE.matcher(type).matches()) {
            return DataTypes.StringType;
        }
        Matcher decimal = DECIMAL_TYPE.matcher(type);
        if (decimal.matches()) {
            int precision = decimal.group(1) == null ? 38 : Integer.parseInt(decimal.group(1));
            int scale = decimal.group(2) == null ? 10 : Integer.parseInt(decimal.group(2));
            if (precision < 1 || precision > 38 || scale < 0 || scale > precision) {
                throw new IllegalArgumentException("Invalid decimal type: " + yarinaType);
            }
            return DecimalType.apply(precision, scale);
        }
        if (MAP_TYPE.matcher(type).matches()) {
            // Yarina attributes are string maps: represent them as MapType(String, String).
            return DataTypes.createMapType(DataTypes.StringType, DataTypes.StringType);
        }
        return switch (type) {
            case "bigint", "long", "int64", "bigserial" -> DataTypes.LongType;
            case "int", "integer", "int32", "serial" -> DataTypes.IntegerType;
            case "smallint", "short", "int16" -> DataTypes.ShortType;
            case "tinyint", "byte" -> DataTypes.ByteType;
            case "boolean", "bool" -> DataTypes.BooleanType;
            case "timestamp", "datetime", "timestamp_ntz" -> DataTypes.TimestampType;
            case "date" -> DataTypes.DateType;
            case "double", "float64" -> DataTypes.DoubleType;
            case "float", "real", "float32" -> DataTypes.FloatType;
            case "binary", "blob", "bytea" -> DataTypes.BinaryType;
            // Structured/unknown payloads are kept as raw JSON strings in the MVP.
            case "json", "struct", "object" -> DataTypes.StringType;
            default -> throw new IllegalArgumentException(
                    "Unsupported Yarina dataType '" + yarinaType + "' for Kafka schema inference");
        };
    }
}
