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

import tools.jackson.core.JacksonException;
import org.yarina.client.api.constant.Status;
import org.yarina.client.api.constant.SystemVarKeys;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.scheduler.lock.ScheduledTaskLockDTO;
import org.yarina.client.api.dto.scheduler.lock.TaskExecutionHeartBeatDTO;
import org.yarina.client.api.dto.scheduler.lock.TaskInstanceReleaseDTO;
import org.yarina.client.api.dto.scheduler.lock.TaskResultDTO;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskDTO;
import org.yarina.client.api.dto.task.SourceConfDTO;
import org.yarina.client.api.exception.TaskConfigurationException;
import org.yarina.client.api.exception.TaskFailedException;
import org.yarina.client.api.utils.ObjectMapping;
import org.yarina.client.rest.config.ConfigRestClientApi;
import org.yarina.client.rest.scheduler.SchedulerRestClientApi;
import org.yarina.jinja.java.JinJavaFactory;
import org.yarina.jinja.java.JinJavaUtils;
import org.yarina.taskexecutor.api.processor.TaskProcessor;
import org.yarina.taskexecutor.configuration.DomainDataSourceServiceProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;


@Service
public class ExecuteService {
    private final Logger logger = LoggerFactory.getLogger(this.getClass());
    private final SchedulerRestClientApi schedulerRestClientApi;
    private final ConfigRestClientApi configRestClientApi;
    private final ConfigurableApplicationContext applicationContext;
    private final HeardBeatService heardBeatService;
    private final DomainDataSourceServiceProperties domainDataSourceServiceProperties;

    public ExecuteService(
            SchedulerRestClientApi schedulerRestClientApi, ConfigRestClientApi configRestClientApi,
            ConfigurableApplicationContext applicationContext,
            HeardBeatService heardBeatService,
            DomainDataSourceServiceProperties domainDataSourceServiceProperties) {
        this.schedulerRestClientApi = schedulerRestClientApi;
        this.configRestClientApi = configRestClientApi;
        this.applicationContext = applicationContext;
        this.heardBeatService = heardBeatService;
        this.domainDataSourceServiceProperties = domainDataSourceServiceProperties;
    }

    /**
     * The configuration of every domain with its data sources and the per-data-source
     * {@code service-properties} map, bound from {@code yarina.task-executor.domains}.
     * Exposed as a Spring bean so the caller decides how the data source properties are used.
     */
    public DomainDataSourceServiceProperties getDomainDataSourceServiceProperties() {
        return domainDataSourceServiceProperties;
    }


    public void takeAndRunTask(ScheduledTaskLockDTO scheduledTaskLockDTO)  {
        TaskResultDTO taskResultDTO = new TaskResultDTO(Status.Task.FAILED, "");
        TaskInstanceReleaseDTO taskInstanceReleaseDTO = new TaskInstanceReleaseDTO(scheduledTaskLockDTO.getLockId(),taskResultDTO);
        TaskExecutionHeartBeatDTO taskExecutionHeartBeatDTO = new TaskExecutionHeartBeatDTO();
        taskExecutionHeartBeatDTO.setLockId(scheduledTaskLockDTO.getLockId());

        try {
            TaskProcessor p = (TaskProcessor) applicationContext.getBean(scheduledTaskLockDTO.getScheduledTaskEffectiveDTO().getTaskProcessor());
            SourceConfDTO sourceConfDTO = configRestClientApi.getSourceConfDTO(scheduledTaskLockDTO.getScheduledTaskEffectiveDTO().getDataSetKeyName());
            // made task globalContext based on task and source information
            JinJavaUtils jinJavaUtils = prepareProperties(
                    sourceConfDTO,
                    scheduledTaskLockDTO.getScheduledTaskEffectiveDTO());

            heardBeatService.start(taskExecutionHeartBeatDTO);

            p.runTask(sourceConfDTO,scheduledTaskLockDTO.getScheduledTaskEffectiveDTO(), jinJavaUtils);
            taskResultDTO.setStatus(Status.Task.SUCCESS);
        } catch (TaskConfigurationException e) {
            logger.error("Task creation error", e);
            taskResultDTO.setStatus(Status.Task.CONF_ERROR);
            taskResultDTO.setCauses(e.toString());
        } catch (TaskFailedException e) {
            logger.error("Task execution error {}", e.getMessage());
            logger.error(e.getMessage(),e);
            taskResultDTO.setStatus(Status.Task.FAILED);
            taskResultDTO.setCauses(e.toString());
        } catch (RuntimeException e) {
            logger.error("Task execution error", e);
            taskResultDTO.setStatus(Status.Task.FAILED);
            taskResultDTO.setCauses(e.toString());
        } finally {
            logger.info("Status {}", taskInstanceReleaseDTO.getTaskResult().getStatus());
            heardBeatService.stop(taskExecutionHeartBeatDTO);
            logger.info("Heartbeat shutdown");

            logger.info(
                    "Release lockid={}, task={}, scheduleName={}, scheduleTargetTimestamp={}, scenarioActName={}, status={}",
                    scheduledTaskLockDTO.getLockId(),
                    scheduledTaskLockDTO.getScheduledTaskEffectiveDTO().getName(),
                    scheduledTaskLockDTO.getScheduledTaskEffectiveDTO().getScheduleKeyName(),
                    scheduledTaskLockDTO.getScheduledTaskEffectiveDTO().getTargetDateTime(),
                    scheduledTaskLockDTO.getScheduledTaskEffectiveDTO().getScenarioActKeyName(),
                    taskInstanceReleaseDTO.getTaskResult().getStatus());

            try{
                schedulerRestClientApi.lockRelease(taskInstanceReleaseDTO);
            }catch (RuntimeException e){
                logger.warn(e.getMessage());
            }
        }
    }

    private JinJavaUtils prepareProperties(
            SourceConfDTO sourceConfDTO,
            ScheduledTaskDTO scheduledTaskDTO
    ) throws TaskConfigurationException {
        // made task globalContext based on task and source information
        JinJavaUtils jinJavaUtils = JinJavaFactory.getJinJavaUtils();
        jinJavaUtils.injectGlobalContext(new HashMap<String,Object>(configRestClientApi.getGlobalVars()));
        Map<String,Object> localContext = new HashMap<>();

        // resolve sources first
        for (DataSourceDTO dataSourceDTO: sourceConfDTO.getDataSources().values()){
            localContext.put(SystemVarKeys.DATASOURCE_KEY, dataSourceDTO);
            localContext.put(SystemVarKeys.SERVICE_KEY, dataSourceDTO.getService());
            dataSourceDTO.getService().setProperties(jinJavaUtils.renderMap(dataSourceDTO.getService().getProperties(),localContext));
            for (DataSetDTO dataSetDTO:sourceConfDTO.getDataSets().values()){
                if (dataSetDTO.getDataSourceKeyName().equals(dataSourceDTO.getKeyName())){
                    localContext.put(SystemVarKeys.DATASET_KEY, dataSetDTO);
                    dataSetDTO.setProperties(jinJavaUtils.renderMap(dataSetDTO.getProperties(),localContext));
                }
            }
            domainDataSourceServiceProperties
                    .getServiceProperties(scheduledTaskDTO.getDomainKeyName(), dataSourceDTO.getKeyName())
                    .ifPresent(map -> dataSourceDTO.getService().getProperties().putAll(map));
        }

        try {
            jinJavaUtils.injectGlobalContext(ObjectMapping.asMap(sourceConfDTO));
            jinJavaUtils.injectGlobalContext(ObjectMapping.asMap(scheduledTaskDTO));
            for (DataSourceDTO ds: sourceConfDTO.getDataSources().values()){
                ds.getService().setProperties(jinJavaUtils.renderMap(ds.getService().getProperties()));
            }
            for(DataSetDTO d: sourceConfDTO.getDataSets().values()){
                d.setProperties(jinJavaUtils.renderMap(d.getProperties()));
            }
            scheduledTaskDTO.setTaskProcessorArgs(jinJavaUtils.renderMap(scheduledTaskDTO.getTaskProcessorArgs()));
        } catch (JacksonException e) {
            throw new TaskConfigurationException(e);
        }
        return jinJavaUtils;
    }

}
