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

package org.yarina.scheduler.service;

import org.apache.kafka.common.KafkaException;
import org.yarina.client.api.constant.Status;
import org.yarina.client.api.dto.configs.schedule.ScheduleEffectiveDTO;
import org.yarina.client.api.dto.configs.schedule.TaskDTO;
import org.yarina.client.api.dto.configs.schedule.TaskExecutionServiceGroupDTO;
import org.yarina.client.api.dto.scheduler.lock.ScheduledTaskLockDTO;
import org.yarina.client.api.dto.scheduler.lock.TaskExecutionHeartBeatDTO;
import org.yarina.client.api.dto.scheduler.lock.TaskInstanceReleaseDTO;
import org.yarina.client.api.dto.scheduler.lock.TaskResultDTO;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskDTO;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskMsgDTO;
import org.yarina.client.api.exception.TaskConfigurationException;
import org.yarina.client.api.utils.Coalesce;
import org.yarina.client.api.utils.DateTimeUtils;
import org.yarina.client.rest.config.ConfigRestClientApi;
import org.yarina.scheduler.configuration.SchedulerTaskRetryProperties;
import org.yarina.scheduler.entities.ScheduleInstance;
import org.yarina.scheduler.entities.ScheduleTaskInstance;
import org.yarina.scheduler.entities.ScheduleTaskInstanceDependency;
import org.yarina.scheduler.entities.ScheduleTaskInstanceExecutionLock;
import org.yarina.scheduler.entities.ScheduledTaskForProducerMessage;
import org.yarina.scheduler.exception.ReleaseTaskStatusChangeException;
import org.yarina.scheduler.exception.ScheduledTaskInstanceLockNotFoundException;
import org.yarina.scheduler.exception.ScheduledTaskNotFoundException;
import org.yarina.scheduler.factory.ScheduleTaskInstanceFactory;
import org.yarina.scheduler.repository.ScheduleTaskInstanceDependencyRepository;
import org.yarina.scheduler.repository.ScheduleTaskInstanceExecutionLockRepository;
import org.yarina.scheduler.repository.ScheduleTaskInstanceRepository;
import org.yarina.scheduler.repository.ScheduledTaskForProducerMessagesRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;


@Service
public class ScheduleTaskInstanceService {
    private final Logger logger = LoggerFactory.getLogger(this.getClass());
    private final ScheduleTaskInstanceRepository repository;
    private final ScheduleTaskInstanceDependencyRepository dependencyRepository;
    private final ScheduleTaskInstanceExecutionLockRepository executionLockRepository;
    private final ScheduledTaskForProducerMessagesRepository scheduledTaskForProducerMessagesRepository;
    private final ScheduledTaskDTOProducerService scheduledTaskDTOProducerService;
    private final ConfigRestClientApi configRestClientApi;
    private final ScheduleTaskInstanceFactory scheduleTaskInstanceFactory;
    private final SchedulerTaskRetryProperties schedulerTaskRetryProperties;
    private final ScheduleEffectiveService scheduleEffectiveService;
    private final TaskExecutionServiceGroupConfigService taskExecutionServiceGroupConfigService;

    public ScheduleTaskInstanceService(
            ScheduleTaskInstanceRepository repository,
            ScheduleTaskInstanceExecutionLockRepository executionLockRepository,
            ScheduleTaskInstanceDependencyRepository dependencyRepository,
            ScheduledTaskDTOProducerService scheduledTaskDTOProducerService,
            ScheduledTaskForProducerMessagesRepository scheduledTaskForProducerMessagesRepository,
            ConfigRestClientApi configRestClientApi,
            ScheduleTaskInstanceFactory scheduleTaskInstanceFactory,
            SchedulerTaskRetryProperties schedulerTaskRetryProperties, ScheduleEffectiveService scheduleEffectiveService, TaskExecutionServiceGroupConfigService taskExecutionServiceGroupConfigService

    ) {
        this.repository = repository;
        this.dependencyRepository = dependencyRepository;
        this.executionLockRepository = executionLockRepository;
        this.scheduledTaskForProducerMessagesRepository = scheduledTaskForProducerMessagesRepository;
        this.configRestClientApi = configRestClientApi;
        this.scheduledTaskDTOProducerService = scheduledTaskDTOProducerService;
        this.scheduleTaskInstanceFactory = scheduleTaskInstanceFactory;
        this.schedulerTaskRetryProperties = schedulerTaskRetryProperties;
        this.scheduleEffectiveService = scheduleEffectiveService;
        this.taskExecutionServiceGroupConfigService = taskExecutionServiceGroupConfigService;
    }


    private void putToQueue(List<ScheduleTaskInstance> list) {
        list.forEach(sti -> {
            sti.setStatus(Status.Task.QUEUED);

            ScheduledTaskForProducerMessage message = new ScheduledTaskForProducerMessage();
            message.setScheduleTaskInstance(sti);
            scheduledTaskForProducerMessagesRepository.save(message);
            repository.saveAndFlush(sti);


        });
    }

    public int addTaskToQueue() {
        List<ScheduleTaskInstance> l = repository
                .findReadyToQueue();
        putToQueue(l);
        return l.size();
    }
    private void checkDomain(TaskDTO taskDTO, ScheduleEffectiveDTO scheduleEffectiveDTO) throws TaskConfigurationException {

        TaskExecutionServiceGroupDTO taskGroup = taskExecutionServiceGroupConfigService
                .getTaskExecutionServiceGroupDTO(taskDTO.getTaskExecutionServiceGroupName());

        String scheduleDomainKeyName = scheduleEffectiveDTO.getDomainKeyName();

        if (taskGroup == null) {
            logger.warn("TaskExecutionServiceGroup {} not found, domain check skipped",
                    taskDTO.getTaskExecutionServiceGroupName());
            return;
        }

        List<String> allowedDomains = new ArrayList<>(taskGroup.getAllowedDomains());

        allowedDomains.add(taskGroup.getDomainKeyName());

        if ( !allowedDomains.contains(  scheduleDomainKeyName))
            throw  new TaskConfigurationException(
                    String.format(
                            "Domain %s not allowed in %s taskExecutionServiceGroup",
                            scheduleDomainKeyName,
                            taskGroup.getName()));
    }
    public Integer produceScheduledTasks() {
        Integer result = 0;
        for (ScheduledTaskForProducerMessage message : scheduledTaskForProducerMessagesRepository.findAll()) {

            ScheduledTaskMsgDTO scheduledTaskMsgDTO = new ScheduledTaskMsgDTO();
            scheduledTaskMsgDTO.setId(message.getScheduleTaskInstance().getId());
            logger.info("schedule={} scenarioAct={} task={}", message.getScheduleTaskInstance().getScheduleScenarioActInstance()
                            .getScheduleInstance()
                            .getConfigScheduleKeyName(),
                    message.getScheduleTaskInstance().getScheduleScenarioActInstance().getConfDataSetKeyName(),
                    message.getScheduleTaskInstance().getName());
            TaskDTO t = null;
            ScheduleTaskInstance scheduleTaskInstance = message.getScheduleTaskInstance();
            ScheduleInstance scheduleInstance = scheduleTaskInstance.getScheduleScenarioActInstance().getScheduleInstance();
            String scheduleKeyName = scheduleInstance.getConfigScheduleKeyName();
            String actName = scheduleTaskInstance.getScheduleScenarioActInstance().getName();
            String taskName = scheduleTaskInstance.getName();
            scheduledTaskMsgDTO.setDomainKeyName(scheduleInstance.getDomainKeyName());

            logger.info("Getting effective taskDTO for schedule={} scenarioAct={} task={}",
                    scheduleKeyName, actName, taskName);
            try {
                t    =  scheduleEffectiveService.getTaskDTO(scheduleKeyName, actName, taskName);
                scheduledTaskMsgDTO.setTaskExecutionServiceGroupName(t.getTaskExecutionServiceGroupName());
                checkDomain(t,scheduleEffectiveService.getScheduleEffectiveDTO(scheduleKeyName));
            } catch (TaskConfigurationException e) {
                logger.warn("Error when getting EffectiveTaskDTO from config service", e);
                scheduleTaskInstance.setStatus(Status.Task.CONF_ERROR);
                scheduleTaskInstance.setCauses(e.getMessage());
                repository.save(scheduleTaskInstance);
                scheduledTaskForProducerMessagesRepository.delete(message);
                continue;
            }

            if (t != null) {

                try {
                    logger.info(
                            "Send scheduledTaskMsgDTO=(id={}  taskExecutionServiceGroupName={})",
                            scheduledTaskMsgDTO.getId(),
                            scheduledTaskMsgDTO.getTaskExecutionServiceGroupName());
                    scheduledTaskDTOProducerService.send(scheduledTaskMsgDTO);
                    scheduledTaskForProducerMessagesRepository.delete(message);

                    result++;
                } catch (KafkaException ke) {
                    logger.error(ke.getLocalizedMessage(), ke);
                }
            }
        }
        return result;
    }

    private ScheduledTaskMsgDTO mapScheduledTaskToMsgDTO(ScheduleTaskInstance sti) {
        ScheduledTaskMsgDTO result = new ScheduledTaskMsgDTO();
        result.setId(sti.getId());
        return result;
    }


    private ScheduledTaskLockDTO mapScheduledTaskLockDTO(ScheduleTaskInstanceExecutionLock l) {
        ScheduledTaskLockDTO result = new ScheduledTaskLockDTO();
        result.setLockId(l.getId());

        result.setScheduledTaskEffectiveDTO(scheduleTaskInstanceFactory.mapScheduledTaskToDTO(l.getScheduleTaskInstance()));
        result.setServiceId(l.getServiceId());
        if (l.getLastHeartBeatDateTime() != null)
            result.setLastHeartBeatDateTime(DateTimeUtils.formatDateTimeFormatWithTZ(l.getLastHeartBeatDateTime()));
        return result;
    }

    private ScheduledTaskLockDTO lockTask(ScheduleTaskInstance sti, String serviceId) {
        sti.setStatus(Status.Task.RUNNING);
        sti.setBeginDateTime(DateTimeUtils.now());
        sti.setEndDateTime(null);
        sti.setServiceId(serviceId);

        ScheduleTaskInstanceExecutionLock beforeLock = new ScheduleTaskInstanceExecutionLock();
        beforeLock.setLastHeartBeatDateTime(DateTimeUtils.now());
        beforeLock.setServiceId(serviceId);
        beforeLock.setScheduleTaskInstance(repository.save(sti));
        ScheduleTaskInstanceExecutionLock afterLock = executionLockRepository.save(beforeLock);

        return mapScheduledTaskLockDTO(afterLock);
    }

    @Transactional
    public ScheduledTaskLockDTO lockTaskById(Long taskId, String serviceId) {
        ScheduleTaskInstance sti = repository.findById(taskId).orElseThrow(() ->
                new ScheduledTaskNotFoundException(taskId, Status.Task.QUEUED));

        if (sti.getStatus().equals(Status.Task.QUEUED))
            return lockTask(sti, serviceId);
        else
            throw new ScheduledTaskNotFoundException(taskId, Status.Task.QUEUED);
    }

    public ScheduleTaskInstanceExecutionLock heartBeat(TaskExecutionHeartBeatDTO taskExecutionHeardBeat) {
        ScheduleTaskInstanceExecutionLock lock =
                executionLockRepository
                        .findById(taskExecutionHeardBeat.getLockId())
                        .orElseThrow(() ->
                                new ScheduledTaskInstanceLockNotFoundException(taskExecutionHeardBeat.getLockId()));

        lock.setLastHeartBeatDateTime(DateTimeUtils.now());
        return executionLockRepository.save(lock);
    }

    @Transactional
    public void releaseTask(TaskInstanceReleaseDTO taskInstanceReleaseDTO) {

        Status.Task newStatus = taskInstanceReleaseDTO.getTaskResult().getStatus();

        if (newStatus == Status.Task.SUCCESS ||
                newStatus == Status.Task.QUEUED ||
                newStatus == Status.Task.FAILED ||
                newStatus == Status.Task.CONF_ERROR) {

            ScheduleTaskInstanceExecutionLock executionLock =
                    executionLockRepository
                            .findById(taskInstanceReleaseDTO.getLockId())
                            .orElseThrow(() ->
                                    new ScheduledTaskInstanceLockNotFoundException(taskInstanceReleaseDTO.getLockId()));

            ScheduleTaskInstance sti = executionLock.getScheduleTaskInstance();

            if (newStatus == Status.Task.QUEUED && sti.getStatus() != Status.Task.RUNNING) {
                throw new ReleaseTaskStatusChangeException(newStatus);
            }

            sti.setStatus(newStatus);
            sti.setCauses(taskInstanceReleaseDTO.getTaskResult().getCauses());

            if (newStatus == Status.Task.QUEUED) {
                sti.setBeginDateTime(null);
                sti.setEndDateTime(null);
                sti.setServiceId(null);
            } else {
                sti.setEndDateTime(DateTimeUtils.now());
            }

            repository.save(sti);
            executionLockRepository.delete(executionLock);
        }
        else
            throw new ReleaseTaskStatusChangeException(newStatus);
    }

    public List<ScheduledTaskDTO> findAll() {
        return repository
                .findAll()
                .stream().map(scheduleTaskInstanceFactory::mapScheduledTaskToDTO)
                .toList();
    }
    public ScheduledTaskDTO findById(Long id){
        return scheduleTaskInstanceFactory.mapScheduledTaskToDTO(
                repository.getReferenceById(id)
        );
    }
    public List<ScheduledTaskLockDTO> getScheduledTaskLockDTOs() {
        return executionLockRepository
                .findAll()
                .stream()
                .map(this::mapScheduledTaskLockDTO).toList();
    }


    public ScheduledTaskLockDTO getScheduledTaskLockDTO(String id) {
        Long idL = Long.valueOf(id);
        return mapScheduledTaskLockDTO(
                executionLockRepository.findById(idL).orElseThrow(() -> {
                    logger.info("Cannot get lock id: {}", idL);
                    return new ScheduledTaskInstanceLockNotFoundException(idL);
                }));

    }

    public int successResolvedDependency() {
        List<ScheduleTaskInstanceDependency> list = dependencyRepository
                .findReadyToSatisfied();

        list.forEach(d -> {
            d.setSatisfied(true);
            dependencyRepository.save(d);
        });

        return list.size();
    }

    public int reTryFailedTasks() {
        List<ScheduleTaskInstance> l = new ArrayList<>();
        l.addAll(
                repository
                        .findByStatus(Status.Task.FAILED)
                        .stream()
                        .filter(this::retryAllowed)
                        .filter(sti -> DateTimeUtils.now()
                                .minus(Duration.ofMillis(schedulerTaskRetryProperties.getLagWhenFailed()))
                                .isAfter(
                                        Coalesce.apply(
                                                sti.getEndDateTime(),
                                                OffsetDateTime.MIN)))
                        .toList());
        l.addAll(
                repository
                        .findByStatus(Status.Task.CONF_ERROR)
                        .stream()
                        .filter(this::retryAllowed)
                        .filter(sti -> DateTimeUtils.now()
                                .minus(Duration.ofMillis(schedulerTaskRetryProperties.getLagWhenConfigFailed()))
                                .isAfter(
                                        Coalesce.apply(
                                                sti.getEndDateTime(),
                                                OffsetDateTime.MIN)))
                        .toList());

        l.forEach(t -> {
            t.setReTryNum(t.getReTryNum() + 1);
            t.setStatus(Status.Task.NEW);
            t.setBeginDateTime(null);
            t.setEndDateTime(null);
            t.setCauses(null);
            ScheduleTaskInstance sti = repository.save(t);
            logger.info("Retry task {}", sti);
        });

        return l.size();
    }

    private boolean retryAllowed(ScheduleTaskInstance sti) {
        return sti.getMaxRetries() == null
                || sti.getMaxRetries() <= 0
                || sti.getReTryNum() < sti.getMaxRetries();
    }

    public int heartBeatLimitExceeded() {

        List<ScheduleTaskInstanceExecutionLock> locks = executionLockRepository
                .findAll()
                .stream()
                .filter(l ->   //todo move to application properties
                        DateTimeUtils.now().minusSeconds(30)
                                .isAfter(l.getLastHeartBeatDateTime()))
                .toList();
        locks.forEach(l -> {
            releaseTask(
                    new TaskInstanceReleaseDTO(
                            l.getId(),
                            new TaskResultDTO(Status.Task.FAILED, "Heart beat limit exceeded")));
            logger.info("Heartbeat limit exceeded for lock {}", l);
        });

        return locks.size();
    }


}
