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

package org.yarina.taskexecutor.service;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.yarina.client.api.dto.scheduler.lock.TaskExecutionHeartBeatDTO;
import org.yarina.client.rest.scheduler.SchedulerRestClientApi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Service
public class HeardBeatService {
    private final Logger logger = LoggerFactory.getLogger(this.getClass());
    private final SchedulerRestClientApi schedulerRestClientApi;
    private final ConcurrentHashMap<Long, TaskExecutionHeartBeatDTO> heartBeatMap = new ConcurrentHashMap<>();

    private final ScheduledExecutorService executor;
    public HeardBeatService(
            SchedulerRestClientApi schedulerRestClientApi,
            @Value("${yarina.task-executor.service.heart-beat-interval-ms}") long intervalMs,
            @Value("${yarina.task-executor.service.heart-beat-initial-delay-ms}") long initialDelayMs) {
        this.schedulerRestClientApi = schedulerRestClientApi;
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "heartbeat-sender");
            t.setDaemon(true);
            return t;
        });
        this.executor.scheduleWithFixedDelay(this::sendHeardBeat, initialDelayMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    public void sendHeardBeat() {
        heartBeatMap.values().forEach(dto -> {
            try {
                logger.info("Preparing heartbeat {}", dto);
                schedulerRestClientApi.lockHeartBeat(dto);
                logger.info("Heartbeat lockId={} sent", dto.getLockId());
            } catch (Exception e) {
                logger.error("Failed to send heartbeat for lockId={}", dto.getLockId(), e);
            }
        });
    }

    public void start(TaskExecutionHeartBeatDTO dto) {
        heartBeatMap.put(dto.getLockId(), dto);
        logger.info("Heartbeat started for lockId={}, total={}", dto.getLockId(), heartBeatMap.size());
    }

    public void stop(TaskExecutionHeartBeatDTO dto) {
        heartBeatMap.remove(dto.getLockId());
        logger.info("Heartbeat stopped for lockId={}, total={}", dto.getLockId(), heartBeatMap.size());
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
        logger.info("Heartbeat executor shut down");
    }
}
