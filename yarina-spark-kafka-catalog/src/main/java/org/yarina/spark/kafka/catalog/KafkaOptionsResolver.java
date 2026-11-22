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

import org.apache.kafka.clients.CommonClientConfigs;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.configs.datasource.ServiceDTO;
import org.yarina.security.SecretResolver;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Builds Kafka client options from {@code DataSourceDTO.service.properties}.
 *
 * <p>Secrets never appear in the catalog/table options: when a {@code SecretProvider} is
 * configured, the JAAS config contains only the {@link #SECRET_PLACEHOLDER}. The secret is
 * resolved immediately before a producer/consumer is created by {@link #materializeSecrets(Map)}.
 * Use {@link #sanitized(Map)} for every log statement.
 */
public final class KafkaOptionsResolver {

    public static final String SECRET_PLACEHOLDER = "${yarina.sasl.password}";

    public static final String OPT_TOPIC = "topic";
    public static final String OPT_KEY_COLUMN = "key.column";
    public static final String OPT_VALUE_FORMAT = "value.format";
    public static final String OPT_STARTING_OFFSETS = "startingOffsets";
    public static final String OPT_ENDING_OFFSETS = "endingOffsets";
    /** Batch-only: inclusive lower broker-time bound (ISO-8601 with offset or epoch milliseconds). */
    public static final String OPT_STARTING_TIMESTAMP = "startingTimestamp";
    /** Batch-only: exclusive upper broker-time bound (ISO-8601 with offset or epoch milliseconds). */
    public static final String OPT_ENDING_TIMESTAMP = "endingTimestamp";
    public static final String OPT_MAX_OFFSETS_PER_TRIGGER = "maxOffsetsPerTrigger";
    public static final String OPT_AUTO_OFFSET_RESET = "auto.offset.reset";
    public static final String OPT_CLIENT_ID = "client.id";
    public static final String OPT_REQUEST_TIMEOUT_MS = "request.timeout.ms";
    public static final String OPT_SASL_MECHANISM = "sasl.mechanism";
    public static final String OPT_SASL_JAAS_CONFIG = "sasl.jaas.config";
    public static final String OPT_SECURITY_PROTOCOL = "security.protocol";

    private static final String SASL_USERNAME = "sasl.username";
    private static final String USERNAME = "username";
    private static final String PASSWORD = "password";
    private static final String LOGIN_MODULE_PLAIN = "org.apache.kafka.common.security.plain.PlainLoginModule";
    private static final String LOGIN_MODULE_SCRAM = "org.apache.kafka.common.security.scram.ScramLoginModule";
    private static final Set<String> SECRET_KEYS = Set.of(
            SecretResolver.OPT_SECRET_PROVIDER, SecretResolver.OPT_SECRET_KEY,
            SecretResolver.PASSWORD_KEY, OPT_SASL_JAAS_CONFIG,
            "vault-url", "vault-role", "vault-k8s-auth-path", "secret-id", "secret-version");
    private static final String MASK = "*****";

    private KafkaOptionsResolver() {
    }

    /**
     * Resolve client options from a datasource and catalog defaults.
     *
     * @param dataSource        datasource with {@code databaseProtocol = kafka} (may be {@code null}
     *                          when only catalog options are used)
     * @param catalogDefaults   default options (spark.sql.catalog.&lt;name&gt;.*)
     * @return options for consumers/producers (with a JAAS placeholder when a provider is used)
     */
    public static Map<String, String> resolve(DataSourceDTO dataSource, Map<String, String> catalogDefaults) {
        Map<String, String> result = new HashMap<>();
        if (catalogDefaults != null) {
            catalogDefaults.forEach((key, value) -> {
                if (key != null && value != null) {
                    result.put(normalizeKey(key), value);
                }
            });
        }

        if (dataSource != null) {
            validateDataSource(dataSource);
            ServiceDTO service = dataSource.getService();
            if (service != null) {
                if (service.getProperties() != null) {
                    service.getProperties().forEach((key, value) -> {
                        String normalized = normalizeKey(key);
                        if (!normalized.startsWith("spark.") && value != null) {
                            result.put(normalized, value);
                        }
                    });
                }
                if (service.getHost() != null && !service.getHost().isBlank()) {
                    String port = service.getPort();
                    String servers = port == null || port.isBlank()
                            ? service.getHost()
                            : service.getHost() + ":" + port.trim();
                    result.put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, servers);
                }
            }
        }

        result.putIfAbsent(OPT_AUTO_OFFSET_RESET, "earliest");
        result.putIfAbsent(OPT_CLIENT_ID, "yarina-kafka-catalog");
        result.putIfAbsent(OPT_REQUEST_TIMEOUT_MS, "30000");

        if (SecretResolver.hasProvider(result)) {
            // Replace any caller-supplied JAAS config: it could contain a plain-text password.
            result.put(OPT_SASL_JAAS_CONFIG, buildJaasConfigWithPlaceholder(result));
        }
        return result;
    }

    private static String normalizeKey(String key) {
        String normalized = key.trim();
        return normalized.startsWith("kafka.") ? normalized.substring("kafka.".length()) : normalized;
    }

    /**
     * Case-insensitive option lookup. Spark passes catalog options through lower-casing maps, while
     * user-supplied options may keep camel case (e.g. {@code maxOffsetsPerTrigger}).
     */
    public static String option(Map<String, String> options, String key) {
        if (options == null) {
            return null;
        }
        String value = options.get(key);
        if (value != null) {
            return value;
        }
        for (Map.Entry<String, String> entry : options.entrySet()) {
            if (key.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** Reject datasources that are clearly not Kafka ones (null is allowed for hand-made DTOs in tests). */
    public static void validateDataSource(DataSourceDTO dataSource) {
        if (dataSource == null) {
            return;
        }
        String dataSourceType = dataSource.getDataSourceType() == null
                ? null : dataSource.getDataSourceType().name().toLowerCase(Locale.ROOT);
        String protocol = dataSource.getDatabaseProtocol() == null
                ? null : dataSource.getDatabaseProtocol().name().toLowerCase(Locale.ROOT);
        if (dataSourceType != null && !dataSourceType.contains("queue") && !dataSourceType.contains("kafka")) {
            throw new IllegalArgumentException(
                    "DataSourceDTO dataSourceType must be 'queue', got: " + dataSourceType);
        }
        if (protocol != null && !protocol.contains("kafka")) {
            throw new IllegalArgumentException(
                    "DataSourceDTO databaseProtocol must be 'kafka', got: " + protocol);
        }
    }

    private static String buildJaasConfigWithPlaceholder(Map<String, String> options) {
        String mechanism = options.getOrDefault(OPT_SASL_MECHANISM, "PLAIN").toUpperCase(Locale.ROOT);
        String loginModule = mechanism.startsWith("SCRAM") ? LOGIN_MODULE_SCRAM : LOGIN_MODULE_PLAIN;
        String username = options.getOrDefault(SASL_USERNAME, options.getOrDefault(USERNAME, ""));
        return loginModule + " required username=\"" + escapeJaas(username)
                + "\" password=\"" + SECRET_PLACEHOLDER + "\";";
    }

    private static String escapeJaas(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * Materialize secrets for a Kafka client instance. Provider keys are removed and the JAAS
     * placeholder is replaced with the resolved secret. The returned map is safe to pass to
     * {@code KafkaProducer}/{@code KafkaConsumer}, but must never be logged.
     */
    public static Map<String, String> materializeSecrets(Map<String, String> options) {
        Map<String, String> resolved = SecretResolver.resolveAndSanitize(new HashMap<>(options));
        String secret = resolved.remove(SecretResolver.PASSWORD_KEY);
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : resolved.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key != null && key.startsWith("yarina.")) {
                continue;
            }
            if (value != null && value.contains(SECRET_PLACEHOLDER)) {
                if (secret == null) {
                    throw new SecurityException(
                            "JAAS secret placeholder present but no SecretProvider is configured");
                }
                value = value.replace(SECRET_PLACEHOLDER, secret);
            }
            result.put(key, value);
        }
        return result;
    }

    /** Convert string options to the property map expected by Kafka clients. */
    public static Map<String, Object> toKafkaProperties(Map<String, String> options) {
        Map<String, Object> properties = new HashMap<>();
        options.forEach((key, value) -> {
            if (key != null && value != null) {
                properties.put(key, value);
            }
        });
        return properties;
    }

    /** Copy of the options with all secret-bearing values masked; safe for logs. */
    public static Map<String, String> sanitized(Map<String, String> options) {
        Map<String, String> result = new LinkedHashMap<>();
        options.forEach((key, value) -> result.put(key, SECRET_KEYS.contains(key) && value != null ? MASK : value));
        return result;
    }
}
