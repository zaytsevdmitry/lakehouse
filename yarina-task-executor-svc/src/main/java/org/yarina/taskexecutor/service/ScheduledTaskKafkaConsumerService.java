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
import org.springframework.web.client.ResourceAccessException;
import org.yarina.client.api.constant.Status;
import org.yarina.client.api.dto.scheduler.lock.ScheduledTaskLockDTO;
import org.yarina.client.api.dto.scheduler.lock.TaskExecutionHeartBeatDTO;
import org.yarina.client.api.dto.scheduler.lock.TaskInstanceReleaseDTO;
import org.yarina.client.api.dto.scheduler.lock.TaskResultDTO;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskMsgDTO;
import org.yarina.client.rest.scheduler.SchedulerRestClientApi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class ScheduledTaskKafkaConsumerService {
    private static final String LISTENER_ID = "scheduled-task-listener";

    private final Logger logger = LoggerFactory.getLogger(this.getClass());
    private final ExecuteService executeService;
    private final SchedulerRestClientApi schedulerRestClientApi;
    private final KafkaListenerEndpointRegistry registry;
    private final String serviceId;
    private final String groupName;

    private final HeardBeatService heardBeatService;

    private final ThreadPoolExecutor taskPool;

    private final AtomicInteger activeTasks = new AtomicInteger(0);

    private final int maxConcurrentTasks;

    public ScheduledTaskKafkaConsumerService(
            ExecuteService executeService,
            SchedulerRestClientApi schedulerRestClientApi,
            KafkaListenerEndpointRegistry registry,
            HeardBeatService heardBeatService,
            @Value("${yarina.task-executor.service.id}") String serviceId,
            @Value("${yarina.task-executor.scheduled.task.kafka.consumer.properties.group.id}") String groupName,
            @Value("${yarina.task-executor.scheduled.task.max-concurrent-tasks}") int maxConcurrentTasks
    ) {
        this.executeService = executeService;
        this.schedulerRestClientApi = schedulerRestClientApi;
        this.registry = registry;
        this.serviceId = serviceId;
        this.groupName = groupName;
        this.heardBeatService = heardBeatService;
        this.maxConcurrentTasks = maxConcurrentTasks;

        this.taskPool = new ThreadPoolExecutor(
                maxConcurrentTasks,                      // corePoolSize
                maxConcurrentTasks,                      // maximumPoolSize
                0L,
                TimeUnit.MILLISECONDS,
                new SynchronousQueue<>(),                // zero size queue
                r -> {
                    Thread t = new Thread(r, "scheduled-task-worker");
                    t.setDaemon(false);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy()     // reject when full
        );
    }

    @KafkaListener(
            id = LISTENER_ID,
            topics = "#{'${yarina.task-executor.scheduled.task.kafka.consumer.topics}'.split(',')}",
            concurrency = "1",
            containerFactory = "containerFactory",
            groupId = "${yarina.task-executor.scheduled.task.kafka.consumer.properties.group.id}",
            properties = {
                    "max.poll.records=1"
            })
    public void listen(ScheduledTaskMsgDTO scheduledTaskMsgDTO, Acknowledgment acknowledgment) throws Exception {

        logger.info("New task: id={} taskGroup {}",
                scheduledTaskMsgDTO.getId(),
                scheduledTaskMsgDTO.getTaskExecutionServiceGroupName());

        if (!scheduledTaskMsgDTO.getTaskExecutionServiceGroupName().equals(groupName)) {
            logger.info("TaskId={} skipped because taskGroup {} not equals {}",
                    scheduledTaskMsgDTO.getId(),
                    scheduledTaskMsgDTO.getTaskExecutionServiceGroupName(),
                    groupName);
            acknowledgment.acknowledge();
            return;
        }

        if (activeTasks.get() >= maxConcurrentTasks) {
            logger.warn("Pool is full, skipping lock acquisition for task id={}", scheduledTaskMsgDTO.getId());
            // ContainerPausingBackOffHandler paused container.
            throw new RejectedExecutionException("Task pool is full before locking");
        }
        ScheduledTaskLockDTO taskInstanceLockDTO = takeLock(scheduledTaskMsgDTO);

        if (taskInstanceLockDTO == null) {
            acknowledgment.acknowledge();   // нечего выполнять — коммитим
            logger.info("No lock taken for task id={}, continuing poll", scheduledTaskMsgDTO.getId());
            return;
        }

        final ScheduledTaskLockDTO lock = taskInstanceLockDTO;
        activeTasks.incrementAndGet();

        try {
            taskPool.submit(() -> submitTask(lock));
        } catch (RejectedExecutionException e) {
            // Change task status back from RUNNING to QUEUED
            backLockToTaskQueuedState(lock,"TaskExecutorScv: Pool is full");
            activeTasks.decrementAndGet();
            logger.warn("Pool is full, task id={} lockId={} rejected, not acking (will be redelivered)",
                    scheduledTaskMsgDTO.getId(), lock.getLockId());
            throw e;
        }

        acknowledgment.acknowledge();

        logger.info("Iteration is done, activeTasks={}", activeTasks.get());
    }

    private void submitTask(ScheduledTaskLockDTO lock ){
        TaskExecutionHeartBeatDTO taskExecutionHeartBeatDTO = new TaskExecutionHeartBeatDTO();
        taskExecutionHeartBeatDTO.setLockId(lock.getLockId());
        TaskResultDTO taskResultDTO = new TaskResultDTO(Status.Task.FAILED);

        try {
            logger.info("Heartbeat start");
            heardBeatService.start(taskExecutionHeartBeatDTO);
            taskResultDTO = executeService.takeAndRunTask(lock.getScheduledTaskEffectiveDTO());
        } catch (Exception e) {
            logger.error("Task execution failed for lockId={}", lock.getLockId(), e);
            taskResultDTO.setCauses(e.getMessage());
        } finally {

            heardBeatService.stop(taskExecutionHeartBeatDTO);
            logger.info("Heartbeat shutdown");
            int remaining = activeTasks.decrementAndGet();
            logger.info("Task finished, lockId={}, activeTasks={}", lock.getLockId(), remaining);
        }
        try{
            TaskInstanceReleaseDTO taskInstanceReleaseDTO = new TaskInstanceReleaseDTO(lock.getLockId(),taskResultDTO);
            schedulerRestClientApi.lockRelease(taskInstanceReleaseDTO);
        }catch (RuntimeException e){
            logger.warn("Failed to release lock {}", lock.getLockId(), e);
        }
    }

    private void backLockToTaskQueuedState(ScheduledTaskLockDTO lock, String causes){
        TaskResultDTO taskResultDTO = new TaskResultDTO(Status.Task.QUEUED, causes);
        TaskInstanceReleaseDTO taskInstanceReleaseDTO = new TaskInstanceReleaseDTO(lock.getLockId(),taskResultDTO);
        try {
            schedulerRestClientApi.lockRelease(taskInstanceReleaseDTO);
        } catch (Exception ex) {
            logger.error("Failed to release lock {} after rejection", lock.getLockId(), ex);
        }
    }


    @PreDestroy
    public void shutdown() {
        logger.info("Shutting down task pool, activeTasks={}", activeTasks.get());
        taskPool.shutdown();
        try {
            if (!taskPool.awaitTermination(60, TimeUnit.SECONDS)) {
                taskPool.shutdownNow();
            }
        } catch (InterruptedException e) {
            taskPool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private ScheduledTaskLockDTO takeLock(ScheduledTaskMsgDTO scheduledTaskMsgDTO)
    {

        try {
            logger.info("Try to lock task id={}", scheduledTaskMsgDTO.getId());

            ScheduledTaskLockDTO taskInstanceLockDTO = schedulerRestClientApi
                    .lockTaskById(scheduledTaskMsgDTO.getId(), serviceId);

            logger.info("Lock taken lockId={}, task={}, scheduleName={}, scheduleTargetTimestamp={}, scenarioActName={}",
                    taskInstanceLockDTO.getLockId(),
                    taskInstanceLockDTO.getScheduledTaskEffectiveDTO().getName(),
                    taskInstanceLockDTO.getScheduledTaskEffectiveDTO().getScheduleKeyName(),
                    taskInstanceLockDTO.getScheduledTaskEffectiveDTO().getTargetDateTime(),
                    taskInstanceLockDTO.getScheduledTaskEffectiveDTO().getScenarioActKeyName());
            return taskInstanceLockDTO;
        } catch (HttpClientErrorException.NotFound nfe) {
            logger.info("Already resolved {}", nfe.getMessage());
            return null;
        } catch (HttpServerErrorException | ResourceAccessException e) {
            logger.warn("Cannot get the lock for task: id={} taskGroup {}, will be retried.",
                    scheduledTaskMsgDTO.getId(),
                    scheduledTaskMsgDTO.getTaskExecutionServiceGroupName());
            logger.error(e.fillInStackTrace().toString());
            throw e;
        }
    }
}