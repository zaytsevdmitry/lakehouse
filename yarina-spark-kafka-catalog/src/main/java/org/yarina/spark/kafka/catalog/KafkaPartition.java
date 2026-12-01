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

import java.util.HashMap;
import java.util.Map;

/** One Kafka partition and its half-open offset range. */
public final class KafkaPartition implements InputPartition {

    private static final long serialVersionUID = 1L;

    private final String topic;
    private final int partition;
    private final long startOffset;
    private final long endOffset;
    private final Map<String, String> options;

    public KafkaPartition(String topic, int partition, long startOffset, long endOffset,
                          Map<String, String> options) {
        this.topic = topic;
        this.partition = partition;
        this.startOffset = startOffset;
        this.endOffset = endOffset;
        this.options = new HashMap<>(options);
    }

    public String topic() {
        return topic;
    }

    public int partition() {
        return partition;
    }

    public long startOffset() {
        return startOffset;
    }

    public long endOffset() {
        return endOffset;
    }

    /** Client options with secret placeholders (materialized on the executor). */
    public Map<String, String> options() {
        return options;
    }
}
