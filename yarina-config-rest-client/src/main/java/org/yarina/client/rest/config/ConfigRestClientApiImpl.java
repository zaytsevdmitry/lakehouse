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

package org.yarina.client.rest.config;

import org.yarina.client.api.constant.Endpoint;
import org.yarina.client.api.dto.vcs.VcsObjectLogDTO;
import org.yarina.client.api.dto.vcs.VcsSyncLogDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetLineageDTO;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.configs.schedule.DriverDTO;
import org.yarina.client.api.dto.configs.dq.QualityMetricsConfDTO;
import org.yarina.client.api.dto.configs.schedule.*;
import org.yarina.client.api.dto.scheduler.lock.ScheduledTaskLockDTO;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskMsgDTO;
import org.yarina.client.api.dto.task.SourceConfDTO;
import org.yarina.client.api.utils.DateTimeUtils;
import org.yarina.client.rest.RestClientHelper;
import org.springframework.core.ParameterizedTypeReference;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;


public class ConfigRestClientApiImpl extends ConfigRestClientApiAbstract {

    private final RestClientHelper restClientHelper;

    public ConfigRestClientApiImpl(RestClientHelper restClientHelper) {
        this.restClientHelper = restClientHelper;
    }


    @Override
    public DriverDTO getDriverDTO(String keyName) {
        return restClientHelper.getDtoOne(keyName, Endpoint.DRIVERS_NAME, DriverDTO.class);
    }

    public DataSourceDTO getDataSourceDTO(String keyName) {
        return restClientHelper.getDtoOne(keyName, Endpoint.DATA_SOURCES_NAME, DataSourceDTO.class);
    }

    public DataSetDTO getDataSetDTO(String keyName) {
        return restClientHelper.getDtoOne(keyName, Endpoint.DATA_SETS_NAME, DataSetDTO.class);
    }

    @Override
    public DataSetLineageDTO getDataSetLineageDTO(String keyName) {
        return getDataSetLineageDTO(keyName, null, null);
    }

    @Override
    public DataSetLineageDTO getDataSetLineageDTO(String keyName, Integer upstreamDepth, Integer downstreamDepth) {
        return restClientHelper.getRestClient()
                .get()
                .uri(uriBuilder -> {
                    var builder = uriBuilder.path(Endpoint.DATA_LINEAGE_DATASET);
                    if (upstreamDepth != null)
                        builder.queryParam("upstreamDepth", upstreamDepth);
                    if (downstreamDepth != null)
                        builder.queryParam("downstreamDepth", downstreamDepth);
                    return builder.build(keyName);
                })
                .retrieve()
                .body(DataSetLineageDTO.class);
    }

    public ScenarioActTemplateDTO getScenarioActTemplateDTO(String keyName) {
        return restClientHelper.getDtoOne(keyName, Endpoint.SCENARIOS_NAME, ScenarioActTemplateDTO.class);
    }

    public ScheduleDTO getScheduleDTO(String keyName) {
        return restClientHelper.getDtoOne(keyName, Endpoint.SCHEDULES_NAME, ScheduleDTO.class);
    }

    public ScheduleEffectiveDTO getScheduleEffectiveDTO(String keyName) {
        return restClientHelper.getDtoOne(keyName, Endpoint.EFFECTIVE_SCHEDULES_NAME, ScheduleEffectiveDTO.class);
    }

    @Override
    public TaskDTO getEffectiveTaskDTO(String scheduleKeyName, String scenarioActName, String taskName) {
        return restClientHelper.getRestClient()
                .get()
                .uri(Endpoint.EFFECTIVE_SCHEDULE_SCENARIOACT_TASK, scheduleKeyName, scenarioActName, taskName)
                .retrieve()
                .body(TaskDTO.class);
    }

    public TaskExecutionServiceGroupDTO getTaskExecutionServiceGroupDTO(String name) {
        return restClientHelper.getDtoOne(name, Endpoint.TASK_EXECUTION_SERVICE_GROUPS_NAME, TaskExecutionServiceGroupDTO.class);
    }

    @Override
    public QualityMetricsConfDTO getQualityMetricsConf(String key) {
        return null;
    }

    public ScheduledTaskMsgDTO getScheduledTaskDTO(String name) {
        return restClientHelper.getDtoOne(name, Endpoint.SCHEDULED_TASKS_ID, ScheduledTaskMsgDTO.class);
    }

    public ScheduledTaskLockDTO getScheduledTaskLockDTO(String id) {
        return restClientHelper.getDtoOne(id, Endpoint.SCHEDULED_TASKS_LOCK_ID, ScheduledTaskLockDTO.class);
    }

    public String getScript(String key) {
        return restClientHelper.getDtoOne(key, Endpoint.SCRIPT_BY_KEY, String.class);
    }
    public SourceConfDTO getSourceConfDTO(String dataSetKeyName) {
        return restClientHelper.getDtoOne(dataSetKeyName, Endpoint.SOURCES_CONF_BY_DATASET_KEY_NAME, SourceConfDTO.class);
    }

    @Override
    public String getDataSetModelScript(String dataSetKeyName) {
        return restClientHelper.getDtoOne(dataSetKeyName, Endpoint.DATASET_MODEL_SCRIPT_BY_DATASET_KEY_NAME, String.class);

    }

    @Override
    public Map<String, String> getGlobalVars() {
        return restClientHelper.getRestClient()
                .get()
                .uri(Endpoint.GLOBAL_VARS)
                .retrieve()
                .body(new ParameterizedTypeReference<Map<String, String>>() {
                });
    }

    @Override
    public String getGlobalVar(String key) {
        return restClientHelper.getDtoOne(key, Endpoint.GLOBAL_VARS_NAME, String.class);
    }

    @Override
    public List<DriverDTO> getDriverDTOList() {
        return Arrays.asList(restClientHelper.getRestClient()
                .get()
                .uri(Endpoint.DRIVERS)
                .retrieve()
                .body(DriverDTO[].class));
    }

    public List<DataSourceDTO> getDataSourceDTOList() {
        return Arrays.asList(restClientHelper.getRestClient()
                .get()
                .uri(Endpoint.DATA_SOURCES)
                .retrieve()
                .body(DataSourceDTO[].class));
    }

    public List<DataSetDTO> getDataSetDTOList() {
        return Arrays.asList(restClientHelper.getRestClient()
                .get()
                .uri(Endpoint.DATA_SETS)
                .retrieve()
                .body(DataSetDTO[].class));
    }

    public List<ScenarioActTemplateDTO> getScenarioActTemplateDTOList() {
        return Arrays.asList(restClientHelper.getRestClient()
                .get()
                .uri(Endpoint.SCENARIOS)
                .retrieve()
                .body(ScenarioActTemplateDTO[].class));
    }

    public List<ScheduleDTO> getScheduleDTOList() {
        return Arrays.asList(restClientHelper.getRestClient()
                .get()
                .uri(Endpoint.SCHEDULES)
                .retrieve()
                .body(ScheduleDTO[].class));
    }

    public List<ScheduleHeaderDTO> getScheduleHeaderDTOList() {
        return Arrays.asList(restClientHelper.getRestClient()
                .get()
                .uri(Endpoint.SCHEDULES_HEADERS)
                .retrieve()
                .body(ScheduleHeaderDTO[].class));
    }

    public List<ScheduleEffectiveDTO> getScheduleEffectiveDTOList(OffsetDateTime dt) {
        return Arrays.asList(restClientHelper.getRestClient()
                .get()
                .uri(
                        Endpoint.EFFECTIVE_SCHEDULES_FROM_DT,
                        DateTimeUtils.formatDateTimeFormatWithTZ(dt))
                .retrieve()
                .body(ScheduleEffectiveDTO[].class));
    }

    public List<TaskExecutionServiceGroupDTO> getTaskExecutionServiceGroupDTOList() {
        return Arrays.asList(restClientHelper.getRestClient()
                .get()
                .uri(Endpoint.TASK_EXECUTION_SERVICE_GROUPS)
                .retrieve()
                .body(TaskExecutionServiceGroupDTO[].class));
    }

    @Override
    public List<QualityMetricsConfDTO> getQualityMetricsConfList() {
        return Arrays.asList(restClientHelper.getRestClient()
                .get()
                .uri(Endpoint.QUALITY_METRICS)
                .retrieve()
                .body(QualityMetricsConfDTO[].class));
    }

    @Override
    public List<QualityMetricsConfDTO> getQualityMetricsConfListByDataSetKeyName(String dataSetKeyName) {
        return Arrays.asList(restClientHelper.getRestClient()
                .get()
                .uri(Endpoint.QUALITY_METRICS_BY_DATASET, dataSetKeyName)
                .retrieve()
                .body(QualityMetricsConfDTO[].class));
    }

    @Override
    public List<VcsSyncLogDTO> getVcsSyncLogDTOList(
            OffsetDateTime from, OffsetDateTime to, String status, String commitId, String domainKeyName) {
        return Arrays.asList(restClientHelper.getRestClient()
                .get()
                .uri(uriBuilder -> {
                    var builder = uriBuilder.path(Endpoint.VCS_SYNC_LOGS)
                            .queryParam("from", DateTimeUtils.formatDateTimeFormatWithTZ(from))
                            .queryParam("to", DateTimeUtils.formatDateTimeFormatWithTZ(to));
                    if (status != null && !status.isBlank())
                        builder.queryParam("status", status);
                    if (commitId != null && !commitId.isBlank())
                        builder.queryParam("commitId", commitId);
                    if (domainKeyName != null && !domainKeyName.isBlank())
                        builder.queryParam("domainKeyName", domainKeyName);
                    return builder.build();
                })
                .retrieve()
                .body(VcsSyncLogDTO[].class));
    }

    @Override
    public List<VcsObjectLogDTO> getVcsObjectLogDTOList(
            String commitId, String kind, OffsetDateTime from, OffsetDateTime to,
            String filePath, String objectName, String domainKeyName) {
        return Arrays.asList(restClientHelper.getRestClient()
                .get()
                .uri(uriBuilder -> {
                    var builder = uriBuilder.path(Endpoint.VCS_OBJECT_LOGS);
                    if (commitId != null && !commitId.isBlank())
                        builder.queryParam("commitId", commitId);
                    if (kind != null && !kind.isBlank())
                        builder.queryParam("kind", kind);
                    if (from != null)
                        builder.queryParam("from", DateTimeUtils.formatDateTimeFormatWithTZ(from));
                    if (to != null)
                        builder.queryParam("to", DateTimeUtils.formatDateTimeFormatWithTZ(to));
                    if (filePath != null && !filePath.isBlank())
                        builder.queryParam("filePath", filePath);
                    if (objectName != null && !objectName.isBlank())
                        builder.queryParam("objectName", objectName);
                    if (domainKeyName != null && !domainKeyName.isBlank())
                        builder.queryParam("domainKeyName", domainKeyName);
                    return builder.build();
                })
                .retrieve()
                .body(VcsObjectLogDTO[].class));
    }

    @Override
    public int deleteDriverDTO(String name) {
        return restClientHelper.deleteDtoByName(name, Endpoint.DRIVERS_NAME);
    }


    public int deleteDataStoreDTO(String name) {
        return restClientHelper.deleteDtoByName(name, Endpoint.DATA_SOURCES_NAME);
    }

    public int deleteDataSetDTO(String name) {
        return restClientHelper.deleteDtoByName(name, Endpoint.DATA_SETS_NAME);
    }

    public int deleteScenarioActTemplateDTO(String name) {
        return restClientHelper.deleteDtoByName(name, Endpoint.SCENARIOS_NAME);
    }

    public int deleteScheduleDTO(String name) {
        return restClientHelper.deleteDtoByName(name, Endpoint.SCHEDULES_NAME);
    }

    public int deleteTaskExecutionServiceGroupDTO(String name) {
        return restClientHelper.deleteDtoByName(name, Endpoint.TASK_EXECUTION_SERVICE_GROUPS_NAME);
    }

    @Override
    public int postDriverDTO(DriverDTO o) {
        return restClientHelper.postDTO(o, Endpoint.DRIVERS);
    }


    public int postDataStoreDTO(DataSourceDTO o) {
        return restClientHelper.postDTO(o, Endpoint.DATA_SOURCES);
    }

    public int postDataSetDTO(DataSetDTO o) {
        return restClientHelper.postDTO(o, Endpoint.DATA_SETS);
    }

    public int postScenarioActTemplateDTO(ScenarioActTemplateDTO o) {
        return restClientHelper.postDTO(o, Endpoint.SCENARIOS);
    }

    public int postScheduleDTO(ScheduleDTO o) {
        return restClientHelper.postDTO(o, Endpoint.SCHEDULES);
    }

    public int postTaskExecutionServiceGroupDTO(TaskExecutionServiceGroupDTO o) {
        return restClientHelper.postDTO(o, Endpoint.TASK_EXECUTION_SERVICE_GROUPS);
    }

    @Override
    public int postQualityMetricsConf(QualityMetricsConfDTO o) {
        return 0;
    }


}