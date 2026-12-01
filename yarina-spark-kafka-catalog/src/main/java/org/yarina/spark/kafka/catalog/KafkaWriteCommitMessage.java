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

import org.apache.spark.sql.connector.write.WriterCommitMessage;

/** Commit message reporting how many records a writer handed to Kafka. */
public final class KafkaWriteCommitMessage implements WriterCommitMessage {

    private static final long serialVersionUID = 1L;

    private final int partitionId;
    private final long taskId;
    private final long recordCount;

    public KafkaWriteCommitMessage(int partitionId, long taskId, long recordCount) {
        this.partitionId = partitionId;
        this.taskId = taskId;
        this.recordCount = recordCount;
    }

    public int partitionId() {
        return partitionId;
    }

    public long taskId() {
        return taskId;
    }

    public long recordCount() {
        return recordCount;
    }

    @Override
    public String toString() {
        return "KafkaWriteCommitMessage{partition=" + partitionId
                + ", task=" + taskId + ", records=" + recordCount + '}';
    }
}
