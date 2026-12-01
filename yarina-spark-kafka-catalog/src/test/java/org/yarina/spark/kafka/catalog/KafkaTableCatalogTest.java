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

import org.apache.spark.sql.catalyst.analysis.NoSuchTableException;
import org.apache.spark.sql.connector.catalog.Identifier;
import org.apache.spark.sql.connector.catalog.Table;
import org.apache.spark.sql.connector.catalog.TableCapability;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.StructField;
import org.apache.spark.sql.util.CaseInsensitiveStringMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.yarina.client.api.constant.Types;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.configs.datasource.ServiceDTO;
import org.yarina.client.api.dto.configs.dataset.ColumnDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;
import org.yarina.client.rest.config.ConfigRestClientApi;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KafkaTableCatalogTest {

    private ConfigRestClientApi client;
    private KafkaTableCatalog catalog;

    @BeforeEach
    void setUp() {
        client = mock(ConfigRestClientApi.class);
        when(client.getDataSetDTO("orders")).thenReturn(dataSet());
        when(client.getDataSourceDTO("kafka_src")).thenReturn(dataSource());
        KafkaCatalogConfig.setConfigRestClientApi(client);
        catalog = new KafkaTableCatalog();
        catalog.initialize("mykafka", new CaseInsensitiveStringMap(Map.of(
                "table.cache.ttl.ms", "60000", "bootstrap.servers", "broker:9092")));
    }

    @AfterEach
    void tearDown() {
        KafkaCatalogConfig.clearConfigRestClientApi();
    }

    @Test
    void loadsTableWithSchemaFromDataSetAndCapabilities() throws Exception {
        Table table = catalog.loadTable(Identifier.of(new String[0], "orders"));

        assertEquals("orders", table.name());
        StructField[] fields = table.schema().fields();
        assertEquals(5, fields.length); // 2 payload + 3 broker metadata columns
        assertEquals("id", fields[0].name());
        assertEquals("name", fields[1].name());

        assertEquals(KafkaTableSchema.COLUMN_TIMESTAMP, fields[2].name());
        assertEquals(DataTypes.TimestampType, fields[2].dataType());
        assertEquals(KafkaTableSchema.COLUMN_OFFSET, fields[3].name());
        assertEquals(DataTypes.LongType, fields[3].dataType());
        assertEquals(KafkaTableSchema.COLUMN_VALUE_SIZE, fields[4].name());
        assertEquals(DataTypes.LongType, fields[4].dataType());
        for (int i = 2; i < fields.length; i++) {
            assertTrue(fields[i].nullable());
            assertTrue(fields[i].metadata().contains(KafkaTableSchema.SYNTHETIC_METADATA_KEY));
        }
        assertEquals(KafkaTableSchema.KIND_BROKER_TIMESTAMP,
                fields[2].metadata().getString(KafkaTableSchema.SYNTHETIC_METADATA_KEY));
        assertEquals(KafkaTableSchema.KIND_OFFSET,
                fields[3].metadata().getString(KafkaTableSchema.SYNTHETIC_METADATA_KEY));
        assertEquals(KafkaTableSchema.KIND_VALUE_SIZE,
                fields[4].metadata().getString(KafkaTableSchema.SYNTHETIC_METADATA_KEY));
        assertTrue(table.capabilities().contains(TableCapability.MICRO_BATCH_READ));
        assertTrue(table.capabilities().contains(TableCapability.BATCH_WRITE));
        assertTrue(table.capabilities().contains(TableCapability.STREAMING_WRITE));
        assertTrue(table.capabilities().contains(TableCapability.ACCEPT_ANY_SCHEMA));
    }

    @Test
    void datasetKeyIsCatalogTableAndTableNameIsKafkaTopic() throws Exception {
        DataSetDTO source = dataSet();
        source.setKeyName("orders_kafka");
        source.setTableName("orders");
        when(client.getDataSetDTO("orders_kafka")).thenReturn(source);

        Table table = catalog.loadTable(Identifier.of(new String[0], "orders_kafka"));

        verify(client).getDataSetDTO("orders_kafka");
        assertEquals("orders_kafka", table.name());
        assertEquals("orders", ((KafkaTable) table).topic());
    }

    @Test
    void cachesLoadedTableForTtl() throws Exception {
        Identifier ident = Identifier.of(new String[0], "orders");

        Table first = catalog.loadTable(ident);
        Table second = catalog.loadTable(ident);
        assertSame(first, second);
        verify(client, times(1)).getDataSetDTO("orders");

        catalog.clearCache();
        catalog.loadTable(ident);
        verify(client, times(2)).getDataSetDTO("orders");
    }

    @Test
    void expiresCachedTableAfterTtl() throws Exception {
        KafkaTableCatalog shortTtlCatalog = new KafkaTableCatalog();
        shortTtlCatalog.initialize("mykafka", new CaseInsensitiveStringMap(Map.of(
                "table.cache.ttl.ms", "40")));
        Identifier ident = Identifier.of(new String[0], "orders");

        shortTtlCatalog.loadTable(ident);
        verify(client, times(1)).getDataSetDTO("orders");
        Thread.sleep(60);
        shortTtlCatalog.loadTable(ident);
        verify(client, times(2)).getDataSetDTO("orders");
    }

    @Test
    void rejectsDdlAndUnknownTables() throws Exception {
        Identifier ident = Identifier.of(new String[0], "orders");
        assertThrows(UnsupportedOperationException.class, () -> catalog.listTables(new String[0]));
        assertThrows(UnsupportedOperationException.class, () -> catalog.dropTable(ident));
        assertThrows(NoSuchTableException.class,
                () -> catalog.loadTable(Identifier.of(new String[0], "missing")));
    }

    private static DataSetDTO dataSet() {
        ColumnDTO id = new ColumnDTO();
        id.setName("id");
        id.setDataType("integer");
        id.setOrder(0);
        ColumnDTO name = new ColumnDTO();
        name.setName("name");
        name.setDataType("string");
        name.setNullable(true);
        name.setOrder(1);

        DataSetDTO dataSet = new DataSetDTO();
        dataSet.setKeyName("orders");
        dataSet.setDataSourceKeyName("kafka_src");
        dataSet.setColumnSchema(List.of(id, name));
        return dataSet;
    }

    private static DataSourceDTO dataSource() {
        ServiceDTO service = new ServiceDTO();
        service.setHost("broker");
        service.setPort("9092");
        DataSourceDTO dataSource = new DataSourceDTO();
        dataSource.setKeyName("kafka_src");
        dataSource.setDataSourceType(Types.DataSourceType.KAFKA);
        dataSource.setService(service);
        return dataSource;
    }
}
