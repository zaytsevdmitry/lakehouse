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
import org.apache.spark.sql.connector.write.DataWriterFactory;
import org.apache.spark.sql.connector.write.PhysicalWriteInfo;
import org.apache.spark.sql.connector.write.WriterCommitMessage;
import org.apache.spark.sql.types.StructType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;

/**
 * Batch write to a Kafka topic.
 *
 * <p>Guarantees are <strong>at-least-once</strong>: records are flushed and acknowledgements are
 * awaited on commit, but {@link #abort(WriterCommitMessage[])} cannot roll back records already
 * accepted by the broker. Idempotent producers reduce duplicates within a single producer session;
 * consumers must still be idempotent.
 */
public class KafkaBatchWrite implements BatchWrite {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaBatchWrite.class);

    private final String topic;
    private final StructType schema;
    private final String keyColumn;
    private final String valueFormat;
    private final String dataSourceKeyName;
    private final Map<String, String> options;
    private final Set<String> excludedColumns;
    private final String producerCacheKey;

    public KafkaBatchWrite(String topic, StructType schema, String keyColumn, String valueFormat,
                           String dataSourceKeyName, Map<String, String> options) {
        this(topic, schema, keyColumn, valueFormat, dataSourceKeyName,
                options, KafkaTableSchema.columnsToExclude(schema));
    }

    public KafkaBatchWrite(String topic, StructType schema, String keyColumn, String valueFormat,
                           String dataSourceKeyName, Map<String, String> options,
                           Set<String> excludedColumns) {
        this.topic = topic;
        this.schema = schema;
        this.keyColumn = keyColumn;
        this.valueFormat = valueFormat;
        this.dataSourceKeyName = dataSourceKeyName;
        this.options = options;
        this.excludedColumns = KafkaTableSchema.immutableCaseInsensitiveSet(excludedColumns);
        this.producerCacheKey = KafkaProducerFactory.cacheKey(dataSourceKeyName, options);
    }

    @Override
    public DataWriterFactory createBatchWriterFactory(PhysicalWriteInfo info) {
        return new KafkaDataWriterFactory(topic, schema, keyColumn, valueFormat, options,
                producerCacheKey, excludedColumns);
    }

    @Override
    public void commit(WriterCommitMessage[] messages) {
        KafkaProducerFactory.flush(producerCacheKey);
        LOG.info("Kafka batch write to topic {} committed: {} partition(s), {} record(s)",
                topic, messages.length, countRecords(messages));
    }

    @Override
    public void abort(WriterCommitMessage[] messages) {
        LOG.warn("Kafka batch write to topic {} aborted after {} partition(s); Kafka is append-only, "
                        + "already acknowledged records cannot be rolled back (at-least-once delivery)",
                topic, messages.length);
    }

    protected KafkaDataWriterFactory createWriterFactory() {
        return new KafkaDataWriterFactory(topic, schema, keyColumn, valueFormat, options,
                producerCacheKey, excludedColumns);
    }

    protected String topic() {
        return topic;
    }

    static long countRecords(WriterCommitMessage[] messages) {
        long total = 0;
        if (messages != null) {
            for (WriterCommitMessage message : messages) {
                if (message instanceof KafkaWriteCommitMessage commit) {
                    total += commit.recordCount();
                }
            }
        }
        return total;
    }
}
