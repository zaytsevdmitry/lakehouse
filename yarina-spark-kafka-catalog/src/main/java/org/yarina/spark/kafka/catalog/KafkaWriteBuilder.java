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

import org.apache.spark.sql.connector.write.BatchWrite;
import org.apache.spark.sql.connector.write.LogicalWriteInfo;
import org.apache.spark.sql.connector.write.Write;
import org.apache.spark.sql.connector.write.WriteBuilder;
import org.apache.spark.sql.connector.write.streaming.StreamingWrite;
import org.apache.spark.sql.types.StructType;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Builds batch and streaming Kafka writes.
 *
 * <p>Write options: {@code topic} (defaults to the table name), {@code key.column} (optional),
 * {@code value.format} ({@code json} only in the MVP).
 */
public final class KafkaWriteBuilder implements WriteBuilder {

    private final String topic;
    private final StructType schema;
    private final Set<String> excludedColumns;
    private final String keyColumn;
    private final String valueFormat;
    private final String dataSourceKeyName;
    private final Map<String, String> options;

    public KafkaWriteBuilder(LogicalWriteInfo info, String defaultTopic,
                             String dataSourceKeyName, Map<String, String> tableOptions) {
        Map<String, String> merged = new HashMap<>(tableOptions);
        if (info != null && info.options() != null) {
            info.options().asCaseSensitiveMap().forEach((key, value) -> {
                if (key != null && value != null) {
                    merged.put(key, value);
                }
            });
        }
        this.options = merged;
        String configuredTopic = KafkaOptionsResolver.option(merged, KafkaOptionsResolver.OPT_TOPIC);
        this.topic = configuredTopic == null || configuredTopic.isBlank() ? defaultTopic : configuredTopic;
        this.keyColumn = KafkaOptionsResolver.option(merged, KafkaOptionsResolver.OPT_KEY_COLUMN);
        String format = KafkaOptionsResolver.option(merged, KafkaOptionsResolver.OPT_VALUE_FORMAT);
        this.valueFormat = format == null || format.isBlank() ? "json" : format;
        this.dataSourceKeyName = dataSourceKeyName;
        this.schema = info == null || info.schema() == null ? null : info.schema();
        this.excludedColumns = KafkaTableSchema.columnsToExclude(this.schema);
        if (schema == null || schema.fields().length == 0) {
            throw new IllegalArgumentException("Write schema is empty; cannot serialize Kafka records");
        }
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("Kafka topic is not configured for write");
        }
    }

    @Override
    public BatchWrite buildForBatch() {
        return new KafkaBatchWrite(topic, schema, keyColumn, valueFormat, dataSourceKeyName,
                options, excludedColumns);
    }

    @Override
    public StreamingWrite buildForStreaming() {
        return new KafkaStreamingWrite(topic, schema, keyColumn, valueFormat, dataSourceKeyName,
                options, excludedColumns);
    }

    @Override
    public Write build() {
        return new KafkaWrite(buildForBatch(), buildForStreaming());
    }
}
