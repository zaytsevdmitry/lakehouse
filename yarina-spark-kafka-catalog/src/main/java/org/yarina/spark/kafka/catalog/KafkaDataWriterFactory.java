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

import org.apache.spark.sql.connector.write.DataWriter;
import org.apache.spark.sql.connector.write.DataWriterFactory;
import org.apache.spark.sql.connector.write.streaming.StreamingDataWriterFactory;
import org.apache.spark.sql.types.StructType;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Creates Kafka data writers for batch and streaming writes (serializable). */
public final class KafkaDataWriterFactory implements DataWriterFactory, StreamingDataWriterFactory {

    private static final long serialVersionUID = 1L;

    private final String topic;
    private final StructType schema;
    private final String keyColumn;
    private final String valueFormat;
    private final Map<String, String> options;
    private final Set<String> excludedColumns;
    private final String producerCacheKey;

    public KafkaDataWriterFactory(String topic, StructType schema, String keyColumn, String valueFormat,
                                  Map<String, String> options, String producerCacheKey) {
        this(topic, schema, keyColumn, valueFormat, options, producerCacheKey,
                KafkaTableSchema.columnsToExclude(schema));
    }

    public KafkaDataWriterFactory(String topic, StructType schema, String keyColumn, String valueFormat,
                                  Map<String, String> options, String producerCacheKey,
                                  Set<String> excludedColumns) {
        this.topic = topic;
        this.schema = schema;
        this.keyColumn = keyColumn;
        this.valueFormat = valueFormat;
        this.options = new HashMap<>(options);
        this.excludedColumns = KafkaTableSchema.immutableCaseInsensitiveSet(excludedColumns);
        this.producerCacheKey = producerCacheKey;
    }

    @Override
    public DataWriter<org.apache.spark.sql.catalyst.InternalRow> createWriter(int partitionId, long taskId) {
        return new KafkaDataWriter(topic, schema, keyColumn, valueFormat, options,
                producerCacheKey, partitionId, taskId, excludedColumns);
    }

    @Override
    public DataWriter<org.apache.spark.sql.catalyst.InternalRow> createWriter(int partitionId, long taskId,
                                                                             long epochId) {
        return createWriter(partitionId, taskId);
    }
}
