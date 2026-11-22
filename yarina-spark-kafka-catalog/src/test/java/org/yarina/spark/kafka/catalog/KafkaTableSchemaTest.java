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

import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.Metadata;
import org.apache.spark.sql.types.MetadataBuilder;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.yarina.client.api.dto.configs.dataset.ColumnDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KafkaTableSchemaTest {

    @AfterEach
    void clearCache() {
        KafkaSchemaResolver.invalidateAll();
    }

    @Test
    void appendsBrokerColumnsWithoutMutatingCachedPayloadSchema() {
        DataSetDTO dataSet = new DataSetDTO();
        dataSet.setKeyName("orders");
        ColumnDTO id = new ColumnDTO();
        id.setName("id");
        id.setDataType("integer");
        dataSet.setColumnSchema(List.of(id));

        StructType payload = KafkaSchemaResolver.resolve(dataSet);
        assertSame(payload, KafkaSchemaResolver.resolve(dataSet));

        StructType augmented = KafkaTableSchema.withBrokerColumns(payload);

        assertNotSame(payload, augmented);
        assertEquals(1, payload.fields().length);
        assertEquals("id", payload.fields()[0].name());
        assertSame(payload.fields()[0], augmented.fields()[0]);
        assertSame(payload, KafkaSchemaResolver.resolve(dataSet));

        StructField[] fields = augmented.fields();
        assertEquals(4, fields.length);
        assertEquals(KafkaTableSchema.COLUMN_TIMESTAMP, fields[1].name());
        assertEquals(DataTypes.TimestampType, fields[1].dataType());
        assertEquals(KafkaTableSchema.COLUMN_OFFSET, fields[2].name());
        assertEquals(DataTypes.LongType, fields[2].dataType());
        assertEquals(KafkaTableSchema.COLUMN_VALUE_SIZE, fields[3].name());
        assertEquals(DataTypes.LongType, fields[3].dataType());
        String[] kinds = {
                KafkaTableSchema.KIND_BROKER_TIMESTAMP,
                KafkaTableSchema.KIND_OFFSET,
                KafkaTableSchema.KIND_VALUE_SIZE
        };
        for (int i = 1; i < fields.length; i++) {
            assertTrue(fields[i].nullable());
            assertTrue(KafkaTableSchema.isSyntheticField(fields[i]));
            assertEquals(kinds[i - 1], fields[i].metadata()
                    .getString(KafkaTableSchema.SYNTHETIC_METADATA_KEY));
        }
    }

    @Test
    void rejectsPayloadColumnsWithSyntheticNamesCaseInsensitively() {
        for (String reserved : KafkaTableSchema.SYNTHETIC_COLUMN_NAMES) {
            StructType payload = new StructType(new StructField[]{
                    new StructField(reserved.toUpperCase(java.util.Locale.ROOT),
                            DataTypes.StringType, true, Metadata.empty())
            });
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> KafkaTableSchema.withBrokerColumns(payload));
            assertTrue(error.getMessage().contains(reserved.toUpperCase(java.util.Locale.ROOT)),
                    error.getMessage());
            assertTrue(error.getMessage().contains("reserved"), error.getMessage());
        }
    }

    @Test
    void detectsSyntheticFieldsAndBuildsWriteExclusions() {
        Metadata marker = new MetadataBuilder()
                .putString(KafkaTableSchema.SYNTHETIC_METADATA_KEY, "customMetadata")
                .build();
        StructType writeSchema = new StructType(new StructField[]{
                new StructField("uid", DataTypes.StringType, false, Metadata.empty()),
                new StructField("custom", DataTypes.StringType, true, marker)
        });

        assertTrue(KafkaTableSchema.isSyntheticField(writeSchema.fields()[1]));
        assertEquals("customMetadata", KafkaTableSchema.syntheticKind(writeSchema.fields()[1]));
        assertFalse(KafkaTableSchema.isSyntheticField(writeSchema.fields()[0]));
        assertTrue(KafkaTableSchema.syntheticColumns(writeSchema).contains("custom"));
        assertTrue(KafkaTableSchema.columnsToExclude(writeSchema).contains("custom"));
        assertTrue(KafkaTableSchema.columnsToExclude(writeSchema)
                .containsAll(KafkaTableSchema.SYNTHETIC_COLUMN_NAMES));
        assertTrue(KafkaTableSchema.isSyntheticColumnName("VaLuEsIzE"));
    }
}
