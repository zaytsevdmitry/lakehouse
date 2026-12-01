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

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Creates and caches idempotent Kafka producers per {@code dataSourceKeyName}. */
public final class KafkaProducerFactory {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaProducerFactory.class);
    private static final ConcurrentMap<String, KafkaProducer<byte[], byte[]>> PRODUCERS = new ConcurrentHashMap<>();

    private KafkaProducerFactory() {
    }

    /** Cache key based on the datasource key and broker list (the secret value is never part of it). */
    public static String cacheKey(String dataSourceKeyName, Map<String, String> options) {
        String source = dataSourceKeyName == null ? "unknown" : dataSourceKeyName;
        String brokers = options == null ? "" : KafkaOptionsResolver.option(options, "bootstrap.servers");
        if (brokers == null) {
            brokers = "";
        }
        return source + "@" + brokers;
    }

    /** Get a cached producer or create a new one. Secrets are resolved only here. */
    public static KafkaProducer<byte[], byte[]> getOrCreate(String cacheKey, Map<String, String> options) {
        KafkaProducer<byte[], byte[]> existing = PRODUCERS.get(cacheKey);
        if (existing != null) {
            return existing;
        }
        synchronized (PRODUCERS) {
            existing = PRODUCERS.get(cacheKey);
            if (existing != null) {
                return existing;
            }
            Map<String, String> properties = KafkaOptionsResolver.materializeSecrets(options);
            properties.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
            properties.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
            properties.putIfAbsent(ProducerConfig.ACKS_CONFIG, "all");
            properties.putIfAbsent(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
            properties.putIfAbsent(ProducerConfig.RETRIES_CONFIG, "3");

            KafkaProducer<byte[], byte[]> producer = createWithFallback(properties, cacheKey);
            PRODUCERS.put(cacheKey, producer);
            return producer;
        }
    }

    private static KafkaProducer<byte[], byte[]> createWithFallback(Map<String, String> properties,
                                                                    String cacheKey) {
        Map<String, Object> kafkaProperties = KafkaOptionsResolver.toKafkaProperties(properties);
        try {
            return new KafkaProducer<>(kafkaProperties);
        } catch (KafkaException e) {
            if (!"true".equalsIgnoreCase(properties.getOrDefault(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true"))) {
                throw e;
            }
            // Not every broker/configuration supports idempotent producers. Falls back to
            // at-least-once without deduplication; nothing secret is included in the log.
            LOG.warn("Idempotent producer is not available for {} ({}); falling back to acks=all without idempotence",
                    cacheKey, e.getClass().getSimpleName());
            properties.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "false");
            properties.put(ProducerConfig.ACKS_CONFIG, "all");
            return new KafkaProducer<>(KafkaOptionsResolver.toKafkaProperties(properties));
        }
    }

    /** Flush a cached producer (used by write commit). */
    public static void flush(String cacheKey) {
        KafkaProducer<byte[], byte[]> producer = PRODUCERS.get(cacheKey);
        if (producer != null) {
            producer.flush();
        }
    }

    /** Close and forget all cached producers (application shutdown / tests). */
    public static void closeAll() {
        synchronized (PRODUCERS) {
            PRODUCERS.values().forEach(producer -> {
                try {
                    producer.close(Duration.ofSeconds(10));
                } catch (RuntimeException e) {
                    LOG.warn("Failed to close a Kafka producer: {}", e.getClass().getSimpleName());
                }
            });
            PRODUCERS.clear();
        }
    }
}
