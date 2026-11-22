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

import org.apache.spark.sql.connector.write.PhysicalWriteInfo;
import org.apache.spark.sql.connector.write.WriterCommitMessage;
import org.apache.spark.sql.connector.write.streaming.StreamingDataWriterFactory;
import org.apache.spark.sql.connector.write.streaming.StreamingWrite;
import org.apache.spark.sql.types.StructType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;

/** Streaming variant of {@link KafkaBatchWrite}; commit messages are flushed by the task writers. */
public final class KafkaStreamingWrite extends KafkaBatchWrite implements StreamingWrite {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaStreamingWrite.class);

    public KafkaStreamingWrite(String topic, StructType schema, String keyColumn, String valueFormat,
                               String dataSourceKeyName, Map<String, String> options) {
        super(topic, schema, keyColumn, valueFormat, dataSourceKeyName, options);
    }

    public KafkaStreamingWrite(String topic, StructType schema, String keyColumn, String valueFormat,
                               String dataSourceKeyName, Map<String, String> options,
                               Set<String> excludedColumns) {
        super(topic, schema, keyColumn, valueFormat, dataSourceKeyName, options, excludedColumns);
    }

    @Override
    public boolean useCommitCoordinator() {
        // BatchWrite and StreamingWrite both declare a default; Spark does not coordinate Kafka writes.
        return false;
    }

    @Override
    public StreamingDataWriterFactory createStreamingWriterFactory(PhysicalWriteInfo info) {
        return createWriterFactory();
    }

    @Override
    public void commit(long epochId, WriterCommitMessage[] messages) {
        LOG.info("Kafka streaming write epoch {} committed: {} record(s)", epochId, countRecords(messages));
    }

    @Override
    public void abort(long epochId, WriterCommitMessage[] messages) {
        LOG.warn("Kafka streaming write epoch {} aborted; Kafka is append-only, already acknowledged "
                        + "records cannot be rolled back (at-least-once delivery)", epochId);
    }
}
