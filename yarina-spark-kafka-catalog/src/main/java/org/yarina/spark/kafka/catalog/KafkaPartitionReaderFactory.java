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

import org.apache.spark.sql.connector.read.InputPartition;
import org.apache.spark.sql.connector.read.PartitionReader;
import org.apache.spark.sql.connector.read.PartitionReaderFactory;
import org.apache.spark.sql.types.StructType;

import java.util.HashMap;
import java.util.Map;

/** Creates readers for {@link KafkaPartition}s. Sent to executors by Spark (serializable). */
public final class KafkaPartitionReaderFactory implements PartitionReaderFactory {

    private static final long serialVersionUID = 1L;

    private final StructType schema;
    private final Map<String, String> options;

    public KafkaPartitionReaderFactory(StructType schema, Map<String, String> options) {
        this.schema = schema;
        this.options = new HashMap<>(options);
    }

    @Override
    public PartitionReader<org.apache.spark.sql.catalyst.InternalRow> createReader(InputPartition partition) {
        if (!(partition instanceof KafkaPartition kafkaPartition)) {
            throw new IllegalArgumentException("Expected KafkaPartition, got: " + partition.getClass().getName());
        }
        return new KafkaPartitionReader(kafkaPartition, schema, options);
    }
}
