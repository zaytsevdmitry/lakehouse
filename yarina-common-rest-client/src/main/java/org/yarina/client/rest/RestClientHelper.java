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

package org.yarina.client.rest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

public class RestClientHelper {
    private final Logger logger = LoggerFactory.getLogger(this.getClass());
    private final RestClient restClient;
    private final Integer MAX_ATTEMPTS = 5;
    private final Integer BASE_DELAY_MS = 1000;


    public RestClientHelper(RestClient restClient) {
        this.restClient = Objects.requireNonNull(restClient);
    }

    public RestClient getRestClient() {
        return restClient;
    }

    public <T> T getDtoOne(String urn, Class<T> clazz) {
        return withRetry(() ->  restClient
                .get()
                .uri(urn)
                .retrieve()
                .body(clazz),
                "getDtoOne(" + urn + ")");
    }

    public <T> T getDtoOne(String dtoName, String urn, Class<T> clazz) {
        return withRetry(() ->  restClient
                .get()
                .uri(urn, dtoName)
                .retrieve()
                .body(clazz),
                "getDtoOne(" + urn + ")");
    }

    public <T> T getDtoOne(Map<String, ?> params, String urn, Class<T> clazz) {
        return withRetry(() ->  restClient
                .get()
                .uri(urn, params)
                .retrieve()
                .body(clazz),
                "getDtoOne(" + urn + ")");
    }

    public <T> T getDtoOne(Object o, String urn, Class<T> clazz) {
        return withRetry(() ->  restClient
                .post()
                .uri(urn)
                .body(o)
                .retrieve()
                .body(clazz), "getDtoOne(" + urn + ")");
    }

    public int putDTO(Object o, String urn) {
        return withRetry(() ->  restClient.put()
                .uri(urn)
                .contentType(MediaType.APPLICATION_JSON)
                .body(o)
                .retrieve()
                .toBodilessEntity().getStatusCode().value(), "putDTO(" + urn + ")");
    }

    public int postDTO(Object o, String urn) {
        return restClient.post()
                .uri(urn)
                .contentType(MediaType.APPLICATION_JSON)
                .body(o)
                .retrieve()
                .toBodilessEntity().getStatusCode().value();
    }

    public <T> T postDTO(Object o, String urn, Class<T> response) {
        return restClient.post()
                .uri(urn)
                .contentType(MediaType.APPLICATION_JSON)
                .body(o)
                .retrieve()
                .body(response);
    }

    public <T> T postDTO(String urn, Class<T> response) {
        return restClient.post()
                .uri(urn)
                .retrieve()
                .body(response);
    }

    public int deleteDtoByName(String id, String urn) {
        return withRetry(() ->  restClient
                .delete()
                .uri(urn, id)
                .retrieve()
                .toBodilessEntity()
                .getStatusCode()
                .value(),
                "deleteDtoByName(" + urn + ")");
    }
    private <T> T withRetry(Supplier<T> action, String operation) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return action.get();
            } catch (RestClientResponseException e) {
                if (e.getStatusCode().is4xxClientError()) {
                    throw e;
                }
                last = e;
                logger.warn("Attempt {}/{} failed for {}: {}", attempt, MAX_ATTEMPTS, operation, e.getMessage());
            } catch (ResourceAccessException e) {
                last = e;
                logger.warn("Attempt {}/{} failed for {}: {}", attempt, MAX_ATTEMPTS, operation, e.getMessage());
            }
            if (attempt < MAX_ATTEMPTS) {
                sleep(BASE_DELAY_MS * attempt, operation);
            }
        }
        throw last;
    }

    private void sleep(long delayMs, String operation) {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted during retry of " + operation, ie);
        }
    }

}
