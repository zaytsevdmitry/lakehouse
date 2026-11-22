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

import org.apache.spark.sql.connector.read.Batch;
import org.apache.spark.sql.connector.read.Scan;
import org.apache.spark.sql.connector.read.streaming.MicroBatchStream;
import org.apache.spark.sql.types.StructType;

import java.util.Map;

/**
 * Spark scan for a Kafka topic: supports batch and micro-batch reads.
 *
 * <p>The schema handed over by {@link KafkaTable} already includes the synthetic broker columns;
 * it is propagated unchanged through the batch/micro-batch readers to each partition reader.
 */
public final class KafkaScan implements Scan {

    private final String topic;
    private final StructType schema;
    private final Map<String, String> options;

    public KafkaScan(String topic, StructType schema, Map<String, String> options) {
        this.topic = topic;
        this.schema = schema;
        this.options = options;
    }

    @Override
    public StructType readSchema() {
        return schema;
    }

    @Override
    public Batch toBatch() {
        return new KafkaBatch(topic, schema, options);
    }

    @Override
    public MicroBatchStream toMicroBatchStream(String checkpointLocation) {
        // A time index is a one-shot snapshot of a topic. In a stream the same bounds would be
        // reapplied to every micro-batch and silently lose data, so fail loudly instead.
        KafkaTimestampOptions timestamps = KafkaTimestampOptions.resolve(options);
        if (!timestamps.isEmpty()) {
            throw new UnsupportedOperationException(KafkaOptionsResolver.OPT_STARTING_TIMESTAMP + " and "
                    + KafkaOptionsResolver.OPT_ENDING_TIMESTAMP + " are supported only by batch reads "
                    + "(spark.read().table(...)), not by readStream()");
        }
        return new KafkaMicroBatchStream(topic, schema, options);
    }

    @Override
    public String description() {
        return "KafkaScan(topic=" + topic + ")";
    }
}
