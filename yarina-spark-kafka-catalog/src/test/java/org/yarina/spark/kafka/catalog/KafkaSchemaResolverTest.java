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
import org.apache.spark.sql.types.DecimalType;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.types.StructType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.yarina.client.api.dto.configs.dataset.ColumnDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KafkaSchemaResolverTest {

    @AfterEach
    void clearCache() {
        KafkaSchemaResolver.invalidateAll();
    }

    @Test
    void mapsAllSupportedTypesAndNullableFlags() {
        DataSetDTO dataSet = dataset(
                column("id", "integer", false),
                column("amount", "bigint", false),
                column("name", "varchar(255)", true),
                column("active", "boolean", false),
                column("created", "timestamp", true),
                column("price", "decimal(12,2)", false),
                column("attributes", "map", true),
                column("payload", "json", true));

        StructType schema = KafkaSchemaResolver.resolve(dataSet);
        StructField[] fields = schema.fields();

        assertEquals(8, fields.length);
        assertEquals(DataTypes.IntegerType, fields[0].dataType());
        assertFalse(fields[0].nullable());
        assertEquals(DataTypes.LongType, fields[1].dataType());
        assertEquals(DataTypes.StringType, fields[2].dataType());
        assertTrue(fields[2].nullable());
        assertEquals(DataTypes.BooleanType, fields[3].dataType());
        assertEquals(DataTypes.TimestampType, fields[4].dataType());
        assertEquals(DecimalType.apply(12, 2), fields[5].dataType());
        assertEquals(DataTypes.createMapType(DataTypes.StringType, DataTypes.StringType), fields[6].dataType());
        assertEquals(DataTypes.StringType, fields[7].dataType());
        assertEquals("payload", fields[7].name());
    }

    @Test
    void cachesByDatasetKeyAndInvalidates() {
        DataSetDTO dataSet = dataset(column("id", "int", false));

        StructType first = KafkaSchemaResolver.resolve(dataSet);
        assertSame(first, KafkaSchemaResolver.resolve(dataSet));

        KafkaSchemaResolver.invalidate(dataSet.getKeyName());
        assertNotSame(first, KafkaSchemaResolver.resolve(dataSet));
    }

    @Test
    void rejectsUnknownTypes() {
        assertThrows(IllegalArgumentException.class, () -> KafkaSchemaResolver.mapDataType("geometry"));
        assertThrows(IllegalArgumentException.class, () -> KafkaSchemaResolver.mapDataType("decimal(5,9)"));
    }

    private static DataSetDTO dataset(ColumnDTO... columns) {
        DataSetDTO dataSet = new DataSetDTO();
        dataSet.setKeyName("orders");
        List<ColumnDTO> schema = new ArrayList<>();
        for (int i = 0; i < columns.length; i++) {
            columns[i].setOrder(i);
            schema.add(columns[i]);
        }
        dataSet.setColumnSchema(schema); // setColumnSchema sorts by order
        return dataSet;
    }

    private static ColumnDTO column(String name, String type, boolean nullable) {
        ColumnDTO column = new ColumnDTO();
        column.setName(name);
        column.setDataType(type);
        column.setNullable(nullable);
        return column;
    }
}
