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

import org.apache.spark.sql.connector.catalog.SupportsRead;
import org.apache.spark.sql.connector.catalog.SupportsWrite;
import org.apache.spark.sql.connector.catalog.Table;
import org.apache.spark.sql.connector.catalog.TableCapability;
import org.apache.spark.sql.connector.read.ScanBuilder;
import org.apache.spark.sql.connector.write.LogicalWriteInfo;
import org.apache.spark.sql.connector.write.WriteBuilder;
import org.apache.spark.sql.types.StructType;
import org.apache.spark.sql.util.CaseInsensitiveStringMap;

import java.util.Map;
import java.util.Set;

/**
 * A Kafka topic exposed as a DataSource V2 table.
 *
 * <p>The schema comes from {@code DataSetDTO.columnSchema}; connection options come from
 * {@code DataSourceDTO.service.properties} merged with catalog options. Both batch/micro-batch
 * reads and batch/streaming writes are supported.
 */
public final class KafkaTable implements Table, SupportsRead, SupportsWrite {

    private static final Set<TableCapability> CAPABILITIES = Set.of(
            TableCapability.BATCH_READ,
            TableCapability.MICRO_BATCH_READ,
            TableCapability.BATCH_WRITE,
            TableCapability.STREAMING_WRITE,
            // Writes build the JSON value from whatever columns the query supplies. Synthetic
            // broker columns may be omitted or projected away, so Spark must not require the
            // write schema to match Table.schema() exactly.
            TableCapability.ACCEPT_ANY_SCHEMA);

    private final String qualifiedName;
    private final String topic;
    private final StructType schema;
    private final String dataSourceKeyName;
    private final Map<String, String> options;
    private final KafkaCatalogConfig config;

    public KafkaTable(String qualifiedName, String topic, StructType schema,
                      String dataSourceKeyName, Map<String, String> options,
                      KafkaCatalogConfig config) {
        this.qualifiedName = qualifiedName;
        this.topic = topic;
        this.schema = schema;
        this.dataSourceKeyName = dataSourceKeyName;
        this.options = options;
        this.config = config;
    }

    @Override
    public String name() {
        return qualifiedName;
    }

    public String topic() {
        return topic;
    }

    @Override
    public StructType schema() {
        return schema;
    }

    @Override
    public Set<TableCapability> capabilities() {
        return CAPABILITIES;
    }

    @Override
    public ScanBuilder newScanBuilder(CaseInsensitiveStringMap scanOptions) {
        Map<String, String> merged = config.mergedOptions(options);
        if (scanOptions != null) {
            merged.putAll(scanOptions.asCaseSensitiveMap());
        }
        return new KafkaScanBuilder(topic, schema, merged);
    }

    @Override
    public WriteBuilder newWriteBuilder(LogicalWriteInfo info) {
        Map<String, String> merged = config.mergedOptions(options);
        return new KafkaWriteBuilder(info, topic, dataSourceKeyName, merged);
    }
}
