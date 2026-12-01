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

import org.junit.jupiter.api.Test;
import org.yarina.client.api.constant.Types;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.configs.datasource.ServiceDTO;
import org.yarina.security.spi.SecretProvider;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KafkaOptionsResolverTest {

    @Test
    void buildsOptionsAndKeepsSecretAsPlaceholder() {
        Map<String, String> options = KafkaOptionsResolver.resolve(kafkaDataSource(), Map.of(
                "auto.offset.reset", "latest"));

        assertEquals("broker:9092", options.get("bootstrap.servers"));
        assertEquals("SASL_SSL", options.get("security.protocol"));
        assertEquals("latest", options.get("auto.offset.reset"));
        assertEquals("30000", options.get("request.timeout.ms"));
        assertTrue(options.get(KafkaOptionsResolver.OPT_SASL_JAAS_CONFIG)
                .contains(KafkaOptionsResolver.SECRET_PLACEHOLDER));
        assertFalse(options.get(KafkaOptionsResolver.OPT_SASL_JAAS_CONFIG).contains("top-secret"));

        Map<String, String> logSafe = KafkaOptionsResolver.sanitized(options);
        assertEquals("*****", logSafe.get("sasl.jaas.config"));
        assertEquals("*****", logSafe.get("secret-key"));
        assertEquals("*****", logSafe.get("secretProvider"));
    }

    @Test
    void resolvesSecretOnlyWhenCreatingAClient() {
        Map<String, String> options = KafkaOptionsResolver.resolve(kafkaDataSource(), Map.of());
        Map<String, String> clientOptions = KafkaOptionsResolver.materializeSecrets(options);

        assertTrue(clientOptions.get(KafkaOptionsResolver.OPT_SASL_JAAS_CONFIG).contains("top-secret"));
        assertFalse(clientOptions.get(KafkaOptionsResolver.OPT_SASL_JAAS_CONFIG)
                .contains(KafkaOptionsResolver.SECRET_PLACEHOLDER));
        assertFalse(clientOptions.containsKey("secretProvider"));
        assertFalse(clientOptions.containsKey("secret-key"));
        assertFalse(clientOptions.containsKey("password"));
    }

    @Test
    void failsWhenPlaceholderCannotBeResolved() {
        Map<String, String> options = Map.of(
                KafkaOptionsResolver.OPT_SASL_JAAS_CONFIG,
                "module required password=\"" + KafkaOptionsResolver.SECRET_PLACEHOLDER + "\";");
        assertThrows(SecurityException.class, () -> KafkaOptionsResolver.materializeSecrets(options));
    }

    @Test
    void acceptsLiteralJaasConfigWithoutProvider() {
        Map<String, String> options = Map.of(
                KafkaOptionsResolver.OPT_SASL_JAAS_CONFIG, "module required username=\"u\" password=\"p\";");
        assertDoesNotThrow(() -> KafkaOptionsResolver.materializeSecrets(options));
    }

    @Test
    void usesCaseInsensitiveOptionLookup() {
        assertEquals("7", KafkaOptionsResolver.option(
                Map.of("MaxOffsetsPerTrigger", "7"), KafkaOptionsResolver.OPT_MAX_OFFSETS_PER_TRIGGER));
    }

    @Test
    void rejectsAnyDataSourceTypeExceptKafka() {
        DataSourceDTO iceberg = kafkaDataSource();
        iceberg.setDataSourceType(Types.DataSourceType.ICEBERG);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> KafkaOptionsResolver.resolve(iceberg, Map.of()));
        assertTrue(error.getMessage().contains("must be '" + Types.DataSourceType.KAFKA + "'"),
                error.getMessage());
        assertTrue(error.getMessage().contains("iceberg"), error.getMessage());

        DataSourceDTO untyped = kafkaDataSource();
        untyped.setDataSourceType(null);
        assertThrows(IllegalArgumentException.class, () -> KafkaOptionsResolver.resolve(untyped, Map.of()));
    }

    private static DataSourceDTO kafkaDataSource() {
        ServiceDTO service = new ServiceDTO();
        service.setHost("broker");
        service.setPort("9092");
        Map<String, String> properties = new HashMap<>();
        properties.put("security.protocol", "SASL_SSL");
        properties.put("sasl.mechanism", "PLAIN");
        properties.put("username", "alice");
        properties.put("secretProvider", TestSecretProvider.class.getName());
        properties.put("secret-key", "secret/data/kafka:password");
        service.setProperties(properties);
        DataSourceDTO dataSource = new DataSourceDTO();
        dataSource.setKeyName("kafka_src");
        dataSource.setDataSourceType(Types.DataSourceType.KAFKA);
        dataSource.setService(service);
        return dataSource;
    }

    /** Test SPI implementation loaded by SecretResolver through the context class loader. */
    public static class TestSecretProvider implements SecretProvider {
        @Override
        public void initialize(Map<String, String> conf) {
            // Nothing to initialise for the test provider.
        }

        @Override
        public String getSecret(String key) {
            assertEquals("secret/data/kafka:password", key);
            return "top-secret";
        }
    }
}
