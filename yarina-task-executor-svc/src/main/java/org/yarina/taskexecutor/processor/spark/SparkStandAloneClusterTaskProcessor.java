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

package org.yarina.taskexecutor.processor.spark;


import org.yarina.client.api.constant.Types;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskDTO;
import org.yarina.client.api.dto.task.SourceConfDTO;
import org.yarina.client.api.exception.TaskConfigurationException;
import org.yarina.client.api.exception.TaskFailedException;
import org.yarina.client.api.utils.Coalesce;
import org.yarina.client.api.utils.conf.SparkConfUtil;
import org.yarina.client.rest.RestClientHelper;
import org.yarina.client.rest.config.ConfigRestClientConstants;
import org.yarina.client.rest.scheduler.SchedulerRestClientConstants;
import org.yarina.client.rest.spark.ApplicationStatus;
import org.yarina.client.rest.spark.SparkRestClientApi;
import org.yarina.client.rest.spark.SparkRestClientApiImpl;
import org.yarina.client.rest.spark.standalone.CreateRequest;
import org.yarina.client.rest.spark.standalone.CreateResponse;
import org.yarina.client.rest.spark.standalone.KillResponse;
import org.yarina.client.rest.spark.standalone.StatusResponse;
import org.yarina.jinja.java.JinJavaUtils;
import org.yarina.taskexecutor.processor.AbstractTaskProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.DefaultUriBuilderFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;


@Service(value = "sparkStandAloneClusterTaskProcessor")
public class SparkStandAloneClusterTaskProcessor extends AbstractTaskProcessor {
    private final Logger logger = LoggerFactory.getLogger(this.getClass());

    private final String restConfUrl;
    private final String restSchedulerUrl;
    private final String MAIN_CLASS_KEY = "deploy.mainClass";
    private final String APP_RESOURCE_KEY = "deploy.appResource";
    private final String CLUSTER_URL_KEY = "deploy.clusterUrl";
    private final RestClient.Builder restClientBuilder;
    private final Integer sparkJobStatusCheckIntervalMs;
    private final long maxWaitToRunningStateTimeoutMs;
    private final int DRIVER_STATE_NULL_LIMIT = 30;

    public SparkStandAloneClusterTaskProcessor(
            RestClient.Builder restClientBuilder,
            @Value("${yarina.client.rest.config.server.url}") String restConfUrl,
            @Value("${yarina.client.rest.scheduler.server.url}") String restSchedulerUrl,
            @Value("${yarina.task-executor.processor.sparkStandAloneClusterTaskProcessor.sparkJobStatusCheckIntervalMs:10000}") Integer sparkJobStatusCheckIntervalMs,
            @Value("${yarina.task-executor.processor.sparkStandAloneClusterTaskProcessor.maxWaitToRunningStateTimeoutMs:120000}") long maxWaitToRunningStateTimeoutMs
    ) {

        this.restConfUrl = restConfUrl;
        this.restSchedulerUrl = restSchedulerUrl;
        this.restClientBuilder = restClientBuilder;
        this.sparkJobStatusCheckIntervalMs = sparkJobStatusCheckIntervalMs;
        this.maxWaitToRunningStateTimeoutMs = maxWaitToRunningStateTimeoutMs;

    }

    @Override
    public void runTask(
            SourceConfDTO sourceConfDTO,
            ScheduledTaskDTO scheduledTaskDTO,
            JinJavaUtils jinJavaUtils) throws TaskFailedException, TaskConfigurationException {
        String targetDataSetKeyName = scheduledTaskDTO.getDataSetKeyName();

        Map<String, String> sparkProperties = SparkConfUtil.extractSparkConFromTaskConf(
                sourceConfDTO, scheduledTaskDTO);

        sourceConfDTO.getDataSources().forEach((s, dataSourceDTO) -> {
            if (dataSourceDTO.getDataSourceType().equals(Types.DataSourceType.DATABASE)){
                String key = String.format("spark.sql.catalog.%s.url", dataSourceDTO.getKeyName());
                if (!sparkProperties.containsKey(key)){
                    sparkProperties.put(
                            key,
                            dataSourceDTO.getDatabaseProtocol().buildConnectionStringTemplate(
                                    dataSourceDTO.getService().getHost(),
                                    Integer.parseInt(dataSourceDTO.getService().getPort()),
                                    dataSourceDTO.getService().getUrn()));
                }
            }
        });
        ScheduledTaskDTO unSparkedTaskConfig = SparkConfUtil.unSparkConf(scheduledTaskDTO);

        DataSourceDTO dataSourceDTO = sourceConfDTO.getDataSourceDTOByDataSetKeyName(targetDataSetKeyName);
        String mainClass = Coalesce.apply(
                scheduledTaskDTO.getTaskProcessorArgs().get(MAIN_CLASS_KEY),
                dataSourceDTO.getService().getProperties().get(MAIN_CLASS_KEY)
        );
        String appResource = Coalesce.apply(
                scheduledTaskDTO.getTaskProcessorArgs().get(APP_RESOURCE_KEY),
                dataSourceDTO.getService().getProperties().get(APP_RESOURCE_KEY)
        );


        Map<String,String> argsMap = new HashMap<>(unSparkedTaskConfig.getTaskProcessorArgs());
        argsMap.put("scheduledTaskId",String.valueOf(scheduledTaskDTO.getId()));
        argsMap.put(ConfigRestClientConstants.restConfKey, restConfUrl);
        argsMap.put(SchedulerRestClientConstants.restSchedulerKey, restSchedulerUrl);

        List<String> appArgs = new ArrayList<>(argsMap
                .entrySet()
                .stream()
                .map(e-> String.format("--%s=%s",e.getKey(),e.getValue()))
                .toList());

        deploy(
                mainClass,
                appResource,
                getMasterUrl(scheduledTaskDTO),
                sparkProperties,
                appArgs);
    }

    public SparkRestClientApi buildSparkRestClientApi(String baseURI) {
        DefaultUriBuilderFactory defaultUriBuilderFactory = new DefaultUriBuilderFactory(baseURI);
        defaultUriBuilderFactory.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.NONE);
        RestClient restClient = restClientBuilder
                .clone()
                .uriBuilderFactory(defaultUriBuilderFactory)
                .build();
        return new SparkRestClientApiImpl(new RestClientHelper(restClient));
    }


    private void deploy(
            String mainClass,
            String appResource,
            String serverUrl,
            Map<String, String> sparkProperties,
            List<String> sparkArgs) throws TaskFailedException, TaskConfigurationException {
        CreateRequest createRequest = new CreateRequest();

        createRequest.setMainClass(mainClass);
        createRequest.setAppResource(appResource);
        createRequest.setSparkProperties(sparkProperties);
        createRequest.setAppArgs(sparkArgs);
        CreateResponse createResponse = null;

        try {
            createResponse =buildSparkRestClientApi(serverUrl).createSubmission(createRequest);
        } catch (RestClientResponseException e) {
            throw new TaskConfigurationException("Deploy failed. Response error", e);
        }

        logger.info(
                "Task  submitted as {}",
                createResponse.getSubmissionId());

        StatusResponse statusResponse = null;
        ApplicationStatus status = null;
        boolean isFinished = false;
        boolean isRunning = false;
        int nullDriverStateCount = 0;
        long startTime = System.currentTimeMillis();

        while (!isFinished) {
            sleep(sparkJobStatusCheckIntervalMs);
            SparkRestClientApi sparkRestClientApi = buildSparkRestClientApi(serverUrl);

            statusResponse = sparkRestClientApi.getStatus(createResponse.getSubmissionId());

            status = ApplicationStatus.nullSafeValueOf(statusResponse.getDriverState());

            logger.info("Spark job {} status {} {}", statusResponse.getSubmissionId(), statusResponse.getDriverState(),statusResponse.getMessage());

            if (!isRunning && ApplicationStatus.RUNNING.equals(status)) {
                isRunning = true;
                logger.info("Spark job {} reached {} state", createResponse.getSubmissionId(), statusResponse.getDriverState());
            }

            if (ApplicationStatus.isFinalStatus(status)) {
                isFinished = true;
            } else if (!isRunning
                    && System.currentTimeMillis() - startTime > maxWaitToRunningStateTimeoutMs) {
                String errMsg = String.format(
                        "Spark job did not reach %s state within %d seconds. Last status: %s",
                        ApplicationStatus.RUNNING.name(),
                        TimeUnit.MILLISECONDS.toSeconds(maxWaitToRunningStateTimeoutMs),
                        statusResponse.getDriverState()
                );
                logger.warn(errMsg);

                killSubmission(sparkRestClientApi,createResponse.getSubmissionId());
                throw new TaskFailedException(errMsg);

            }

            // Spark master reports success=false with no driverState once the
            // driver record is gone; without this check the poll loop never ends
            if (isRunning && ApplicationStatus.UNKNOWN.equals(status)) {
                if ( nullDriverStateCount >= DRIVER_STATE_NULL_LIMIT) {
                    String errMsg = String.format(
                            "Spark job lost after %s state (driverState=%s). Check cluster task information for submissionId=%s",
                            ApplicationStatus.RUNNING.name(),
                            statusResponse.getDriverState(),
                            statusResponse.getSubmissionId());

                    killSubmission(sparkRestClientApi,createResponse.getSubmissionId());
                    throw new TaskFailedException(errMsg);
                }
                nullDriverStateCount++;
            } else {
                nullDriverStateCount = 0;
            }
        }
        if (ApplicationStatus.isNegativeStatus(status))
            throw new TaskFailedException(String.format("Spark job state is %s. %s", statusResponse.getDriverState(), statusResponse.getMessage()));
    }


    private void killSubmission(
            SparkRestClientApi sparkRestClientApi,
            String submissionId){
        try {

            KillResponse killResponse =  sparkRestClientApi.killSubmission(submissionId);
            logger.info(killResponse.getMessage());
        } catch (Exception e) {
            logger.warn("Failed to kill Spark submission {}", submissionId);
            logger.debug(e.getMessage(),e);
        }

    }

    private String getMasterUrl(
            ScheduledTaskDTO scheduledTaskDTO) throws TaskConfigurationException {

        String result =  scheduledTaskDTO.getTaskProcessorArgs().getOrDefault(CLUSTER_URL_KEY,"");

        if ("".equals(result))
            throw new TaskConfigurationException(String.format("Cluster url is empty %s", CLUSTER_URL_KEY));

        return result;
    }
}
