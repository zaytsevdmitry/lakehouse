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
import org.apache.spark.sql.connector.write.Write;
import org.apache.spark.sql.connector.write.streaming.StreamingWrite;

/** Generic Spark write used by {@code WriteBuilder.build()} (Spark 3.5 uses the typed overloads). */
public final class KafkaWrite implements Write {

    private final BatchWrite batchWrite;
    private final StreamingWrite streamingWrite;

    public KafkaWrite(BatchWrite batchWrite, StreamingWrite streamingWrite) {
        this.batchWrite = batchWrite;
        this.streamingWrite = streamingWrite;
    }

    @Override
    public BatchWrite toBatch() {
        return batchWrite;
    }

    @Override
    public StreamingWrite toStreaming() {
        return streamingWrite;
    }

    @Override
    public String description() {
        return "KafkaWrite";
    }
}
