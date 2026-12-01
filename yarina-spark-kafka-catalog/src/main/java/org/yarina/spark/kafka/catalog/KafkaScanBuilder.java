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

import org.apache.spark.sql.connector.read.Scan;
import org.apache.spark.sql.connector.read.ScanBuilder;
import org.apache.spark.sql.types.StructType;

import java.util.Map;

/** Builds a {@link KafkaScan} from catalog/table/query options. */
public final class KafkaScanBuilder implements ScanBuilder {

    private final String topic;
    private final StructType schema;
    private final Map<String, String> options;

    public KafkaScanBuilder(String topic, StructType schema, Map<String, String> options) {
        this.topic = topic;
        this.schema = schema;
        this.options = options;
    }

    @Override
    public Scan build() {
        return new KafkaScan(topic, schema, options);
    }
}
