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

import org.yarina.client.api.dto.configs.ScriptReferenceDTO;
import org.yarina.client.api.dto.vcs.VcsObjectLogDTO;
import org.yarina.client.api.dto.vcs.VcsSyncLogDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetLineageDTO;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.configs.schedule.DriverDTO;
import org.yarina.client.api.dto.configs.dq.QualityMetricsConfDTO;
import org.yarina.client.api.dto.configs.schedule.*;
import org.yarina.client.api.dto.task.SourceConfDTO;
import org.yarina.client.rest.exception.ScriptBuildException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;


public interface ConfigRestClientApi {


    DriverDTO getDriverDTO(String name);

    DataSourceDTO getDataSourceDTO(String name);

    DataSetDTO getDataSetDTO(String name);

    DataSetLineageDTO getDataSetLineageDTO(String name);

    /**
     * Fetches the lineage cone of a data set with optional depth limits.
     *
     * @param name           key name of the target data set
     * @param upstreamDepth  maximum number of source hops; {@code null} means unlimited, {@code 0} disables upstream
     * @param downstreamDepth maximum number of receiver hops; {@code null} means unlimited, {@code 0} disables downstream
     */
    default DataSetLineageDTO getDataSetLineageDTO(String name, Integer upstreamDepth, Integer downstreamDepth) {
        return getDataSetLineageDTO(name);
    }

    ScenarioActTemplateDTO getScenarioActTemplateDTO(String name);

    ScheduleDTO getScheduleDTO(String name);

    ScheduleEffectiveDTO getScheduleEffectiveDTO(String name);

    TaskDTO getEffectiveTaskDTO(String schedule, String scenarioAct, String task);

    TaskExecutionServiceGroupDTO getTaskExecutionServiceGroupDTO(String name);

    QualityMetricsConfDTO getQualityMetricsConf(String key);

    String getScript(String key);

    String getScriptByListOfReference(List<ScriptReferenceDTO> scriptReferences) throws ScriptBuildException;

    SourceConfDTO getSourceConfDTO(String dataSetKeyName);

    String getDataSetModelScript(String dataSetKeyName);

    /**
     * Get all global variables of the complex.
     *
     * @return map of global variable names to their values
     */
    Map<String, String> getGlobalVars();

    /**
     * Get the value of a single global variable by its key.
     *
     * @param key name of the global variable
     * @return value of the global variable
     */
    String getGlobalVar(String key);

    List<DriverDTO> getDriverDTOList();

    List<DataSourceDTO> getDataSourceDTOList();

    List<DataSetDTO> getDataSetDTOList();

    List<ScenarioActTemplateDTO> getScenarioActTemplateDTOList();

    List<ScheduleDTO> getScheduleDTOList();

    List<ScheduleHeaderDTO> getScheduleHeaderDTOList();

    List<ScheduleEffectiveDTO> getScheduleEffectiveDTOList(OffsetDateTime dt);

    List<TaskExecutionServiceGroupDTO> getTaskExecutionServiceGroupDTOList();

    List<QualityMetricsConfDTO> getQualityMetricsConfList();

    List<QualityMetricsConfDTO> getQualityMetricsConfListByDataSetKeyName(String dataSetKeyName);

    List<VcsSyncLogDTO> getVcsSyncLogDTOList(
            OffsetDateTime from, OffsetDateTime to, String status, String commitId, String domainKeyName);

    List<VcsObjectLogDTO> getVcsObjectLogDTOList(
            String commitId, String kind, OffsetDateTime from, OffsetDateTime to,
            String filePath, String objectName, String domainKeyName);

    int deleteDriverDTO(String name);

    int deleteDataStoreDTO(String name);

    int deleteDataSetDTO(String name);

    int deleteScenarioActTemplateDTO(String name);

    int deleteScheduleDTO(String name);

    int deleteTaskExecutionServiceGroupDTO(String name);

    int postDriverDTO(DriverDTO o);

    int postDataStoreDTO(DataSourceDTO o);

    int postDataSetDTO(DataSetDTO o);

    int postScenarioActTemplateDTO(ScenarioActTemplateDTO o);

    int postScheduleDTO(ScheduleDTO o);

    int postTaskExecutionServiceGroupDTO(TaskExecutionServiceGroupDTO o);

    int postQualityMetricsConf(QualityMetricsConfDTO o);
}

