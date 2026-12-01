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
import org.apache.spark.sql.connector.catalog.TableCatalog;
import org.apache.spark.sql.connector.catalog.TableChange;
import org.apache.spark.sql.connector.expressions.Transform;
import org.apache.spark.sql.types.StructType;
import org.apache.spark.sql.util.CaseInsensitiveStringMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.rest.config.ConfigRestClientApi;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Spark DataSource V2 catalog that exposes Kafka topics as tables.
 *
 * <p>Register it in a Spark session:
 * <pre>{@code
 * spark.conf().set("spark.sql.catalog.mykafka",
 *         "org.yarina.spark.kafka.catalog.KafkaTableCatalog");
 * }</pre>
 *
 * <p>A table is resolved by topic name: {@code mykafka.<topic>} looks up a {@code DataSetDTO}
 * through {@link ConfigRestClientApi} and derives the schema and connection options from Yarina
 * configuration. Loaded tables are cached with a configurable TTL (5 minutes by default).
 * The catalog is read/write-only: DDL is deliberately unsupported.
 */
public final class KafkaTableCatalog implements TableCatalog {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaTableCatalog.class);

    private final ConcurrentMap<Identifier, CacheEntry> cache = new ConcurrentHashMap<>();
    private String name;
    private KafkaCatalogConfig config;

    /** Required public no-arg constructor for the Spark catalog plugin SPI. */
    public KafkaTableCatalog() {
    }

    @Override
    public void initialize(String name, CaseInsensitiveStringMap options) {
        this.name = name;
        this.config = KafkaCatalogConfig.from(name, options);
        LOG.info("Initialized Kafka catalog '{}' (table cache TTL {} ms)", name, config.cacheTtlMs());
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Identifier[] listTables(String[] namespace) {
        // MVP: topics are resolved by name; enumerating Kafka topics is intentionally out of scope.
        throw new UnsupportedOperationException("listTables is not supported by the Kafka catalog");
    }

    @Override
    public Table loadTable(Identifier ident) throws NoSuchTableException {
        if (ident == null || ident.name() == null) {
            throw new NoSuchTableException(ident);
        }
        Identifier key = Identifier.of(ident.namespace(), ident.name());
        CacheEntry cached = cache.get(key);
        if (cached != null && !cached.expired(config.cacheTtlMs())) {
            return cached.table;
        }
        cache.remove(key, cached);

        ConfigRestClientApi client = KafkaCatalogConfig.resolveConfigRestClientApi(config.defaultOptions());
        if (client == null) {
            throw new IllegalStateException("No ConfigRestClientApi available for Kafka catalog '"
                    + name + "'. Inject it with KafkaCatalogConfig.setConfigRestClientApi(...) "
                    + "or set the 'configRestClientApi' catalog option to a provider FQCN.");
        }

        DataSetDTO dataSet = client.getDataSetDTO(ident.name());
        if (dataSet == null) {
            throw new NoSuchTableException(ident);
        }
        // KafkaSchemaResolver stays payload-only (and cached); broker columns are added to a new schema.
        StructType payloadSchema = KafkaSchemaResolver.resolve(dataSet);
        StructType schema = KafkaTableSchema.withBrokerColumns(payloadSchema);

        DataSourceDTO dataSource = dataSet.getDataSourceKeyName() == null
                ? null : client.getDataSourceDTO(dataSet.getDataSourceKeyName());
        Map<String, String> options = KafkaOptionsResolver.resolve(
                dataSource, config.mergedOptions(dataSet.getProperties()));

        // The catalog identifier is DataSetDTO.keyName (used for the metadata lookup above), while
        // the physical Kafka topic is DataSetDTO.tableName. They may differ: a target dataset and
        // its Kafka source dataset can share a table name but have different key names.
        String topic = dataSet.getTableName() == null || dataSet.getTableName().isBlank()
                ? ident.name() : dataSet.getTableName();
        KafkaTable table = new KafkaTable(
                qualifyName(ident),
                topic,
                schema,
                dataSet.getDataSourceKeyName(),
                options,
                config);
        cache.put(key, new CacheEntry(table, System.currentTimeMillis()));
        return table;
    }

    private static String qualifyName(Identifier ident) {
        String[] namespace = ident.namespace();
        if (namespace == null || namespace.length == 0) {
            return ident.name();
        }
        return String.join(".", namespace) + "." + ident.name();
    }

    @Override
    public void invalidateTable(Identifier ident) {
        if (ident != null) {
            cache.remove(Identifier.of(ident.namespace(), ident.name()));
        }
    }

    @Override
    public Table createTable(Identifier ident, StructType schema, Transform[] partitions,
                             Map<String, String> properties) {
        throw new UnsupportedOperationException("DDL is not supported by the Kafka catalog");
    }

    @Override
    public Table alterTable(Identifier ident, TableChange... changes) {
        throw new UnsupportedOperationException("DDL is not supported by the Kafka catalog");
    }

    @Override
    public boolean dropTable(Identifier ident) {
        throw new UnsupportedOperationException("DDL is not supported by the Kafka catalog");
    }

    @Override
    public void renameTable(Identifier ident, Identifier newIdent) {
        throw new UnsupportedOperationException("DDL is not supported by the Kafka catalog");
    }

    /** Remove all cached tables (useful after a configuration change). */
    public void clearCache() {
        cache.clear();
    }

    private static final class CacheEntry {
        private final KafkaTable table;
        private final long createdAtMs;

        private CacheEntry(KafkaTable table, long createdAtMs) {
            this.table = table;
            this.createdAtMs = createdAtMs;
        }

        private boolean expired(long ttlMs) {
            return System.currentTimeMillis() - createdAtMs >= ttlMs;
        }
    }
}
