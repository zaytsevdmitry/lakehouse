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

import org.yarina.client.rest.config.ConfigRestClientApi;
import org.apache.spark.sql.util.CaseInsensitiveStringMap;

import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Configuration of a {@link KafkaTableCatalog} instance.
 *
 * <p>All options are taken from {@code spark.sql.catalog.<catalog>.*} (or supplied by a Spark job
 * through the catalog options). The following keys are understood:
 * <ul>
 *   <li>{@code bootstrap.servers} — default broker list; a {@code DataSourceDTO} may override it;</li>
 *   <li>{@code table.cache.ttl.ms} — TTL of the {@code loadTable} cache (default: 5 minutes);</li>
 *   <li>{@code configRestClientApi} — FQCN of a no-arg {@link ConfigRestClientApi} implementation;</li>
 *   <li>{@code use.spark.kafka.connector} — reserved compatibility flag (currently the catalog
 *       reads/writes with the Kafka client directly, see README);</li>
 *   <li>any other option is passed to Kafka consumers/producers as a default.</li>
 * </ul>
 *
 * <p>The configuration client may also be injected with {@link #setConfigRestClientApi(ConfigRestClientApi)}
 * from a Spark job ({@code StreamingService}, task processor, etc.), which is the recommended way
 * in Yarina applications that already own a client bean.
 */
public final class KafkaCatalogConfig {

    public static final String OPT_TABLE_CACHE_TTL_MS = "table.cache.ttl.ms";
    public static final String OPT_CONFIG_REST_CLIENT_API = "configRestClientApi";
    public static final String OPT_USE_SPARK_KAFKA_CONNECTOR = "use.spark.kafka.connector";
    public static final String OPT_BOOTSTRAP_SERVERS = "bootstrap.servers";
    public static final long DEFAULT_CACHE_TTL_MS = 300_000L;

    private static volatile ConfigRestClientApi injectedConfigRestClientApi;

    private final String catalogName;
    private final Map<String, String> defaultOptions;
    private final long cacheTtlMs;
    private final boolean useSparkKafkaConnector;

    private KafkaCatalogConfig(String catalogName, Map<String, String> defaultOptions,
                               long cacheTtlMs, boolean useSparkKafkaConnector) {
        this.catalogName = catalogName;
        this.defaultOptions = Collections.unmodifiableMap(new HashMap<>(defaultOptions));
        this.cacheTtlMs = cacheTtlMs;
        this.useSparkKafkaConnector = useSparkKafkaConnector;
    }

    /** Build a config from Spark catalog options. */
    public static KafkaCatalogConfig from(String name, CaseInsensitiveStringMap options) {
        Map<String, String> optionsMap = options == null
                ? Collections.emptyMap()
                : options.asCaseSensitiveMap();
        long ttl = parseLong(KafkaOptionsResolver.option(optionsMap, OPT_TABLE_CACHE_TTL_MS),
                DEFAULT_CACHE_TTL_MS);
        String connectorFlag = KafkaOptionsResolver.option(optionsMap, OPT_USE_SPARK_KAFKA_CONNECTOR);
        boolean useConnector = Boolean.parseBoolean(connectorFlag == null ? "false" : connectorFlag);
        return new KafkaCatalogConfig(name, optionsMap, ttl, useConnector);
    }

    private static long parseLong(String value, long defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * Inject the configuration REST client used by every catalog instance in this JVM.
     * Spark creates catalog plugins itself, so a static injection point (or the
     * {@code configRestClientApi} option) is the way to reuse an existing client bean.
     */
    public static void setConfigRestClientApi(ConfigRestClientApi api) {
        injectedConfigRestClientApi = api;
    }

    /** For tests only: removes the statically injected client. */
    public static void clearConfigRestClientApi() {
        injectedConfigRestClientApi = null;
    }

    /**
     * Resolve the configuration REST client: an injected instance wins, otherwise the
     * {@code configRestClientApi} option is used to instantiate one via reflection.
     *
     * @return client, or {@code null} when the catalog has no way to load metadata
     */
    public static ConfigRestClientApi resolveConfigRestClientApi(Map<String, String> options) {
        ConfigRestClientApi injected = injectedConfigRestClientApi;
        if (injected != null) {
            return injected;
        }
        String className = KafkaOptionsResolver.option(options, OPT_CONFIG_REST_CLIENT_API);
        if (className == null || className.isBlank()) {
            return null;
        }
        try {
            Class<?> clazz = Thread.currentThread().getContextClassLoader().loadClass(className.trim());
            if (!ConfigRestClientApi.class.isAssignableFrom(clazz)) {
                throw new IllegalArgumentException(
                        "Class " + className + " must implement " + ConfigRestClientApi.class.getName());
            }
            return (ConfigRestClientApi) clazz.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot instantiate ConfigRestClientApi: " + className, e);
        }
    }

    public String catalogName() {
        return catalogName;
    }

    public Map<String, String> defaultOptions() {
        return defaultOptions;
    }

    public long cacheTtlMs() {
        return cacheTtlMs;
    }

    public boolean useSparkKafkaConnector() {
        return useSparkKafkaConnector;
    }

    /** Catalog defaults overwritten by the supplied (table/scan/write) options. */
    public Map<String, String> mergedOptions(Map<String, String> overrides) {
        Map<String, String> result = new HashMap<>(defaultOptions);
        if (overrides != null) {
            overrides.forEach((key, value) -> {
                if (key != null && value != null) {
                    result.put(key.toLowerCase(Locale.ROOT), value);
                }
            });
        }
        return result;
    }
}
