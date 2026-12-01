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
package org.yarina.task.proxy.spark.scheduler;

import jakarta.annotation.PreDestroy;
import org.yarina.task.proxy.spark.adapter.SparkAdapter;
import org.yarina.task.proxy.spark.config.ProxyConfig;
import org.yarina.task.proxy.spark.dto.ExternalStatus;
import org.yarina.task.proxy.spark.dto.SubmissionResponse;
import org.yarina.task.proxy.spark.repository.SparkSubmissionRepository;
import org.yarina.task.proxy.spark.service.SparkMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.yarina.task.proxy.spark.service.SparkProxyService;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Component
public class CleanupScheduler {

    private static final Logger log = LoggerFactory.getLogger(CleanupScheduler.class);

    private final SparkSubmissionRepository repository;
    private final SparkAdapter adapter;
    private final TransactionTemplate transactionTemplate;
    private final ScheduledExecutorService schedulerExecutor;
    private final long pollIntervalMs;
    private final int poolSize;
    private final int batchSize;
    private final long retentionSeconds;
    private final List<ScheduledFuture<?>> futures = new CopyOnWriteArrayList<>();
    private final SparkProxyService sparkProxyService;
    public CleanupScheduler(SparkSubmissionRepository repository,
                            SparkAdapter adapter,
                            TransactionTemplate transactionTemplate,
                            SparkMetrics sparkMetrics,
                            ProxyConfig config,
            SparkProxyService sparkProxyService) {
        this.repository = repository;
        this.adapter = adapter;
        this.transactionTemplate = transactionTemplate;
        this.pollIntervalMs = config.getCleanup().getPollIntervalMs();
        this.batchSize = config.getCleanup().getBatchSize();
        this.poolSize = config.getCleanup().getPoolSize();
        this.retentionSeconds = config.getCleanup().getRetentionSeconds();
        this.sparkProxyService = sparkProxyService;
        this.schedulerExecutor = Executors.newScheduledThreadPool(poolSize, r -> {
            Thread t = new Thread(r, "cleanup-scheduler");
            t.setDaemon(true);
            return t;
        });
        startPolling();
        log.info("CleanupScheduler initialized. poolSize={}, pollIntervalMs={}, batchSize={}, retentionSeconds={}",
                poolSize, pollIntervalMs, batchSize, retentionSeconds);
    }

    private void startPolling() {
        for (int i = 0; i < poolSize; i++) {
            futures.add(schedulerExecutor.scheduleWithFixedDelay(
                    this::processBatch, 0, pollIntervalMs, TimeUnit.MILLISECONDS));
        }
    }

    @PreDestroy
    public void shutdown() {
        log.info("Shutting down CleanupScheduler");
        futures.forEach(f -> f.cancel(false));
        schedulerExecutor.shutdownNow();
    }

    private void processBatch() {
        SubmissionResponse submissionResponse = sparkProxyService.clear();
        log.info("Cleanup batch is {} ", submissionResponse.success());
    }
}
