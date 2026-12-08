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
import org.yarina.client.api.dto.scheduler.lock.ScheduledTaskLockDTO;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskMsgDTO;
import org.yarina.client.rest.scheduler.SchedulerRestClientApi;
import org.yarina.taskexecutor.exception.TaskLockTryExcessedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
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
    private final Integer maxLockRetries;
    private final Integer maxLockRetriesDuration;

    /**
     * Пул для выполнения задач. Размер пула задаётся параметром max-concurrent-tasks.
     * Очередь неограниченная, но фактически в ней не может накопиться много задач:
     * при заполнении пула контейнер ставится на паузу и новые сообщения не вычитываются.
     */
    private final ThreadPoolExecutor taskPool;

    /**
     * Точный счётчик активных задач. getActiveCount() у ThreadPoolExecutor приблизительный,
     * поэтому используем свой счётчик как основной, а getActiveCount() — как страховку в finally.
     */
    private final AtomicInteger activeTasks = new AtomicInteger(0);

    private final int maxConcurrentTasks;

    public ScheduledTaskKafkaConsumerService(
            ExecuteService executeService,
            SchedulerRestClientApi schedulerRestClientApi,
            KafkaListenerEndpointRegistry registry,
            @Value("${yarina.task-executor.service.id}") String serviceId,
            @Value("${yarina.task-executor.scheduled.task.kafka.consumer.properties.group.id}") String groupName,
            @Value("${yarina.task-executor.service.max-lock-retries}") Integer maxLockRetries,
            @Value("${yarina.task-executor.service.max-lock-retries-duration-ms}") Integer maxLockRetriesDuration,
            @Value("${yarina.task-executor.service.max-concurrent-tasks:1}") int maxConcurrentTasks
    ) {
        this.executeService = executeService;
        this.schedulerRestClientApi = schedulerRestClientApi;
        this.registry = registry;
        this.serviceId = serviceId;
        this.groupName = groupName;
        this.maxLockRetries = maxLockRetries;
        this.maxLockRetriesDuration = maxLockRetriesDuration;
        this.maxConcurrentTasks = maxConcurrentTasks;

        this.taskPool = new ThreadPoolExecutor(
                maxConcurrentTasks,
                maxConcurrentTasks,
                0L,
                TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "scheduled-task-worker");
                    t.setDaemon(false);
                    return t;
                }
        );
    }

    @KafkaListener(
            id = LISTENER_ID,
            topics = "#{'${yarina.task-executor.scheduled.task.kafka.consumer.topics}'.split(',')}",
            concurrency = "1",
            containerFactory = "containerFactory",
            properties = {
                    "max.poll.records=1"
            })
    public void listen(ScheduledTaskMsgDTO scheduledTaskMsgDTO, Acknowledgment acknowledgment) throws Exception {

        logger.info("New task: id={} taskGroup {}",
                scheduledTaskMsgDTO.getId(),
                scheduledTaskMsgDTO.getTaskExecutionServiceGroupName());

        ScheduledTaskLockDTO taskInstanceLockDTO = null;

        if (scheduledTaskMsgDTO.getTaskExecutionServiceGroupName().equals(groupName)) {
            taskInstanceLockDTO = takeLockWithReTries(scheduledTaskMsgDTO, 0);
        } else {
            logger.info(
                    "TaskId={} skipped because taskGroup {} not equals {}",
                    scheduledTaskMsgDTO.getId(),
                    scheduledTaskMsgDTO.getTaskExecutionServiceGroupName(),
                    groupName);
        }

        // Коммитим получение сообщения до начала выполнения — контроль выполнения передан внешней системе.
        acknowledgment.acknowledge();

        if (taskInstanceLockDTO == null) {
            logger.info("No lock taken for task id={}, continuing poll", scheduledTaskMsgDTO.getId());
            return;
        }

        final ScheduledTaskLockDTO lock = taskInstanceLockDTO;

        // Инкремент до submit, чтобы к моменту проверки порога счётчик уже учитывал новую задачу.
        int running = activeTasks.incrementAndGet();

        taskPool.submit(() -> {
            try {
                executeService.takeAndRunTask(lock);
            } catch (Exception e) {
                logger.error("Task execution failed for lockId={}", lock.getLockId(), e);
                // При необходимости здесь можно отправить FAIL во внешнюю систему,
                // если executeService этого не делает.
            } finally {
                int remaining = activeTasks.decrementAndGet();
                int poolActive = taskPool.getActiveCount();
                logger.info("Task finished, lockId={}, activeTasks={}, poolActive={}",
                        lock.getLockId(), remaining, poolActive);
                // Снимаем паузу, если пул больше не заполнен. Проверяем и по счётчику, и по пулу.
                maybeResume(remaining, poolActive);
            }
        });

        // Если пул заполнен — ставим контейнер на паузу. pause() лишь выставляет флаг,
        // который будет применён перед следующим poll(). Т.к. мы вне цикла poll(), это сработает.
        if (running >= maxConcurrentTasks) {
            pauseContainer();
        }

        logger.info("Iteration is done, activeTasks={}", activeTasks.get());
    }

    /**
     * Снимает паузу, если в пуле есть свободное место.
     * Вызывается из потока пула (в finally) — безопасно, т.к. pause()/resume() лишь выставляют флаг.
     */
    private void maybeResume(int activeByCounter, int activeByPool) {
        int active = Math.max(activeByCounter, activeByPool);
        if (active < maxConcurrentTasks) {
            resumeContainer();
        }
    }

    private void pauseContainer() {
        MessageListenerContainer container = registry.getListenerContainer(LISTENER_ID);
        if (container != null && container.isRunning() && !container.isPauseRequested()) {
            logger.info("Pausing Kafka listener container '{}'", LISTENER_ID);
            container.pause();
        }
    }

    private void resumeContainer() {
        MessageListenerContainer container = registry.getListenerContainer(LISTENER_ID);
        if (container != null && container.isPauseRequested()) {
            logger.info("Resuming Kafka listener container '{}'", LISTENER_ID);
            container.resume();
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

    private ScheduledTaskLockDTO takeLockWithReTries(ScheduledTaskMsgDTO scheduledTaskMsgDTO, int tryNum)
            throws TaskLockTryExcessedException, InterruptedException {

        if (tryNum == maxLockRetries) {
            throw new TaskLockTryExcessedException(tryNum);
        }

        ScheduledTaskLockDTO taskInstanceLockDTO = null;

        try {
            logger.info("Trying to lock task id={}", scheduledTaskMsgDTO.getId());

            taskInstanceLockDTO = schedulerRestClientApi.lockTaskById(scheduledTaskMsgDTO.getId(), serviceId);

            logger.info("Lock taken lockId={}, task={}, scheduleName={}, scheduleTargetTimestamp={}, scenarioActName={}",
                    taskInstanceLockDTO.getLockId(),
                    taskInstanceLockDTO.getScheduledTaskEffectiveDTO().getName(),
                    taskInstanceLockDTO.getScheduledTaskEffectiveDTO().getScheduleKeyName(),
                    taskInstanceLockDTO.getScheduledTaskEffectiveDTO().getTargetDateTime(),
                    taskInstanceLockDTO.getScheduledTaskEffectiveDTO().getScenarioActKeyName());

        } catch (HttpClientErrorException.NotFound nfe) {
            logger.info("Already resolved {}", nfe.getMessage());
        } catch (HttpServerErrorException e) {
            logger.warn("Cannot get the lock for task: id={} taskGroup {}, tryNum {}",
                    scheduledTaskMsgDTO.getId(),
                    scheduledTaskMsgDTO.getTaskExecutionServiceGroupName(),
                    tryNum);

            logger.error(e.fillInStackTrace().toString());
            logger.info("Waiting {} ms", maxLockRetriesDuration);
            Thread.sleep(maxLockRetriesDuration);
            tryNum++;
            logger.info("Retry {} to lock task id={}", tryNum, scheduledTaskMsgDTO.getId());
            taskInstanceLockDTO = takeLockWithReTries(scheduledTaskMsgDTO, tryNum);
        }
        return taskInstanceLockDTO;
    }
}