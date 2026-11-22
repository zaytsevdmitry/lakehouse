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

import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.Metadata;
import org.apache.spark.sql.types.MetadataBuilder;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Broker metadata exposed as synthetic, read-only columns of a Kafka table.
 *
 * <p>The payload schema produced by {@link KafkaSchemaResolver} stays untouched: broker columns are
 * appended to a <em>new</em> {@link StructType}. Synthetic fields are nullable and carry the
 * {@link #SYNTHETIC_METADATA_KEY} marker so the write path can drop them before building the JSON
 * message value. This makes {@code SELECT * FROM kafka_table} safe round-trip metadata.
 */
public final class KafkaTableSchema {

    /** Name of the synthetic column with the broker timestamp (Spark TimestampType, microseconds). */
    public static final String COLUMN_TIMESTAMP = "timestamp";
    /** Name of the synthetic column with the {@code ConsumerRecord.offset()} value. */
    public static final String COLUMN_OFFSET = "offset";
    /** Name of the synthetic column with the byte length of {@code ConsumerRecord.value()}. */
    public static final String COLUMN_VALUE_SIZE = "valueSize";

    /** Field metadata key used to flag synthetic columns in a table/write schema. */
    public static final String SYNTHETIC_METADATA_KEY = "yarina.kafka.synthetic";
    /** Metadata value for {@link #COLUMN_TIMESTAMP}. */
    public static final String KIND_BROKER_TIMESTAMP = "brokerTimestamp";
    /** Metadata value for {@link #COLUMN_OFFSET}. */
    public static final String KIND_OFFSET = "offset";
    /** Metadata value for {@link #COLUMN_VALUE_SIZE}. */
    public static final String KIND_VALUE_SIZE = "valueSize";

    /** Reserved synthetic column names (case-insensitive). */
    public static final Set<String> SYNTHETIC_COLUMN_NAMES = immutableCaseInsensitiveSet(
            List.of(COLUMN_TIMESTAMP, COLUMN_OFFSET, COLUMN_VALUE_SIZE));

    private KafkaTableSchema() {
    }

    /**
     * Append broker metadata columns to a payload schema without modifying the payload schema.
     *
     * @throws IllegalArgumentException if a payload column already uses a synthetic name
     *                                  (case-insensitively)
     */
    public static StructType withBrokerColumns(StructType payloadSchema) {
        if (payloadSchema == null) {
            throw new IllegalArgumentException("Payload schema is required to add Kafka broker columns");
        }
        StructField[] payloadFields = payloadSchema.fields();
        for (StructField field : payloadFields) {
            if (isSyntheticColumnName(field.name())) {
                throw new IllegalArgumentException("Payload column '" + field.name()
                        + "' uses reserved synthetic Kafka column name; rename it in the dataset schema "
                        + "(reserved names: " + SYNTHETIC_COLUMN_NAMES + ")");
            }
        }

        StructField[] fields = new StructField[payloadFields.length + 3];
        System.arraycopy(payloadFields, 0, fields, 0, payloadFields.length);
        int index = payloadFields.length;
        fields[index++] = syntheticField(COLUMN_TIMESTAMP, DataTypes.TimestampType, KIND_BROKER_TIMESTAMP);
        fields[index++] = syntheticField(COLUMN_OFFSET, DataTypes.LongType, KIND_OFFSET);
        fields[index] = syntheticField(COLUMN_VALUE_SIZE, DataTypes.LongType, KIND_VALUE_SIZE);
        return new StructType(fields);
    }

    /** Case-insensitive check for reserved synthetic column names. */
    public static boolean isSyntheticColumnName(String name) {
        return name != null && SYNTHETIC_COLUMN_NAMES.contains(name);
    }

    /** True when the field carries the synthetic-column metadata marker. */
    public static boolean isSyntheticField(StructField field) {
        return field != null && field.metadata() != null
                && field.metadata().contains(SYNTHETIC_METADATA_KEY);
    }

    /** Return the synthetic kind stored in field metadata, or {@code null} for a payload field. */
    public static String syntheticKind(StructField field) {
        if (!isSyntheticField(field)) {
            return null;
        }
        return field.metadata().getString(SYNTHETIC_METADATA_KEY);
    }

    /** Names of fields marked as synthetic by metadata in the given schema. */
    public static Set<String> syntheticColumns(StructType schema) {
        Set<String> names = new LinkedHashSet<>();
        if (schema != null) {
            for (StructField field : schema.fields()) {
                if (isSyntheticField(field) || isSyntheticColumnName(field.name())) {
                    names.add(field.name());
                }
            }
        }
        return immutableCaseInsensitiveSet(names);
    }

    /**
     * All column names the write path must exclude: the fixed synthetic names plus any field marked
     * as synthetic in the write schema (metadata may be lost by a Spark projection).
     */
    public static Set<String> columnsToExclude(StructType schema) {
        Set<String> names = new LinkedHashSet<>(SYNTHETIC_COLUMN_NAMES);
        if (schema != null) {
            for (StructField field : schema.fields()) {
                if (isSyntheticField(field)) {
                    names.add(field.name());
                }
            }
        }
        return immutableCaseInsensitiveSet(names);
    }

    /** Immutable case-insensitive copy of the supplied names. */
    public static Set<String> immutableCaseInsensitiveSet(Collection<String> names) {
        Set<String> result = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (names != null) {
            result.addAll(names);
        }
        return Collections.unmodifiableSet(result);
    }

    private static StructField syntheticField(String name, org.apache.spark.sql.types.DataType type,
                                              String kind) {
        Metadata metadata = new MetadataBuilder().putString(SYNTHETIC_METADATA_KEY, kind).build();
        return new StructField(name, type, true, metadata);
    }
}
