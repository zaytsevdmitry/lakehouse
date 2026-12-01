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

package org.yarina.jinja.java.functions;

import com.hubspot.jinjava.interpret.Context;
import com.hubspot.jinjava.interpret.JinjavaInterpreter;
import org.yarina.client.api.constant.Types;
import org.yarina.client.api.dto.configs.NameDescriptionAbstract;
import org.yarina.client.api.dto.configs.dataset.ColumnDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetConstraintDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;
import org.yarina.client.api.utils.ObjectMapping;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.*;
import java.util.stream.Collectors;


public class TaskProcessConfigExtractor {
    private static final Logger logger = LoggerFactory.getLogger(TaskProcessConfigExtractor.class);

    /**
     * Builds a Jinja template expression for a table reference within its schema
     * ({@code <databaseSchemaName>.<tableName>}), falling back to {@code <tableName>}
     * when {@code databaseSchemaName} is undefined or empty.
     *
     * @param dataSetKeyName the unique key name of the dataset
     * @return a Jinja template string for a schema-qualified or unqualified table name
     * @throws IllegalArgumentException if {@code dataSetKeyName} is null or blank
     */
    public static String ref(String dataSetKeyName) {
        if (dataSetKeyName == null || dataSetKeyName.isBlank()){
            logger.error("Error in Jinjava function. Attribute 'dataSet' cannot be blank");
            throw new IllegalArgumentException("Attribute 'dataSet' can not be blank");
        }
        else {

            String result =
                    "{% if dataSets['" + dataSetKeyName + "'].databaseSchemaName is defined %}" +
                            "{{ dataSets['" + dataSetKeyName + "'].databaseSchemaName~'.'~dataSets['" + dataSetKeyName + "'].tableName }}" +
                            "{% else %}" +
                            "{{ dataSets['" + dataSetKeyName + "'].tableName }}\n" +
                            "{% endif %}";
            System.out.println(result);
            return result;
        }
    }

    /**
     * Builds a Jinja template expression for a fully qualified catalog table reference.
     * Renders {@code <dataSourceKeyName>.<databaseSchemaName>.<tableName>} when {@code databaseSchemaName}
     * is defined and non-empty, or falls back to a two-level {@code <dataSourceKeyName>.<tableName>}
     * reference for schema-less sources (e.g., Kafka).
     *
     * @param dataSetKeyName the unique key name of the dataset
     * @return a Jinja template string resolving to a 2-level or 3-level table identifier
     * @throws IllegalArgumentException if {@code dataSetKeyName} is null or blank
     */
    public static String refCat(String dataSetKeyName) {
        if (dataSetKeyName == null || dataSetKeyName.isBlank()) {
            throw new IllegalArgumentException("Attribute 'dataSetKeyName' can not be blank");
        }
        String ds = "dataSets['" + dataSetKeyName + "']";
        return "{% if " + ds + ".databaseSchemaName is defined and " + ds + ".databaseSchemaName != '' %}" +
                "{{ " + ds + ".dataSourceKeyName~'.'~" + ds + ".databaseSchemaName~'.'~" + ds + ".tableName }}" +
                "{% else %}" +
                "{{ " + ds + ".dataSourceKeyName~'.'~" + ds + ".tableName }}" +
                "{% endif %}";
    }

    public static String extractColumnsDDL(List<LinkedHashMap<String,String>> columnList) {
        if (columnList == null || columnList.isEmpty())
            throw new IllegalArgumentException("Attribute 'columnDTOS' can not be blank");
        try {
            List<String> resultList = new ArrayList<>();
            List<ColumnDTO> columnDTOS = columnList
                    .stream()
                    .map(s -> {
                        try {
                            return ObjectMapping.stringToObject(ObjectMapping.asJsonStringPretty(s),ColumnDTO.class);
                        } catch (IOException e) {
                            logger.error(e.getMessage());
                            throw new RuntimeException(e);
                        }
                    })
                    .toList();
            columnDTOS
                    .stream().map(columnDTO ->  columnDTO.getName() + " " + columnDTO.getDataType())
                            //columnDTO.get("name") + " " + columnDTO.get("dataType"))
                    .forEach(resultList::add);

            String result = String.join(",\n", resultList);

            System.out.println(result);
            return result;
        } catch (Exception e) {
           logger.error(e.getMessage());
            throw e;
        }

    }

    private static Optional<Map.Entry<String,DataSetConstraintDTO>> findByType(
            DataSetDTO dataSetDTO,
            Types.ConstraintType constraintType){
        Optional<Map.Entry<String,DataSetConstraintDTO>> result = dataSetDTO
                .getConstraints()
                .entrySet()
                .stream()
                .filter(e -> e.getValue().getType().equals(constraintType))
                .findFirst();
        return result;
    }
    private static List<String> getKeyColumnNames(
        DataSetDTO dataSetDTO){
    return Arrays.stream(
            findByType(dataSetDTO, Types.ConstraintType.PRIMARY)
            .orElseGet(() ->
                    findByType(dataSetDTO, Types.ConstraintType.UNIQUE)
                            .orElseThrow(() ->
                                    new IllegalArgumentException(
                                            String.format("Attribute 'dataSetDTO'='%s' must contain primary or unique constraint",dataSetDTO.getKeyName()))))
            .getValue()
            .getColumns()
            .split(","))
            .map(String::trim)
            .toList();
    }
    public static String extractMergeOn(Map<String,Object> dataSetMap, String targetAlias, String queryAlias) {
        if (dataSetMap == null)
            throw new IllegalArgumentException("Attribute 'dataSetDTO' can not be null");
        try {
            DataSetDTO dataSetDTO =
                    ObjectMapping.stringToObject(ObjectMapping.asJsonStringPretty(dataSetMap),DataSetDTO.class);
            List<String> keyColNames = getKeyColumnNames(dataSetDTO);

            return dataSetDTO
                    .getColumnSchema()
                    .stream()
                    .filter(columnDTO -> keyColNames.contains(columnDTO.getName()))
                    .map(columnDTO ->
                            targetAlias + "." + columnDTO.getName() + " = "
                                    + queryAlias + "." + columnDTO.getName())
                    .collect(Collectors.joining("\n AND "));
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }

    public static String extractMergeUpdate(Map<String,Object> dataSetMap,  String queryAlias) {
        if (dataSetMap == null)
            throw new IllegalArgumentException("Attribute 'dataSetDTO' can not be null");
        if (queryAlias == null || queryAlias.isBlank())
            throw new IllegalArgumentException("Attribute 'queryAlias' can not be blank");

        try {
            DataSetDTO dataSetDTO =
                    ObjectMapping.stringToObject(ObjectMapping.asJsonStringPretty(dataSetMap),DataSetDTO.class);

            List<String> keyColNames = getKeyColumnNames(dataSetDTO);

            return dataSetDTO
                    .getColumnSchema()
                    .stream()
                    .filter(columnDTO -> !keyColNames.contains(columnDTO.getName()))
                    .map(columnDTO ->
                            "\t\t\t" +  columnDTO.getName() + " = "
                                    + queryAlias + "." + columnDTO.getName())
                    .collect(Collectors.joining(",\n"));
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }
    public static String extractMergeInsertValues(Map<String,Object> dataSetMap, String queryAlias) {
        if (dataSetMap == null)
            throw new IllegalArgumentException("Attribute 'dataSetDTO' can not be null");
        try {
            DataSetDTO dataSetDTO =
                    ObjectMapping.stringToObject(ObjectMapping.asJsonStringPretty(dataSetMap),DataSetDTO.class);

            return dataSetDTO
                    .getColumnSchema()
                    .stream()
                    .map(columnDTO -> queryAlias + "." + columnDTO.getName())
                    .collect(Collectors.joining(","));
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }
    public static String extractColumnsCS(Map<String,Object> dataSetMap) {
        if (dataSetMap == null)
            throw new IllegalArgumentException("Attribute 'dataSetDTO' can not be null");
        try {
            DataSetDTO dataSetDTO =
                    ObjectMapping.stringToObject(ObjectMapping.asJsonStringPretty(dataSetMap),DataSetDTO.class);

            return dataSetDTO
                    .getColumnSchema()
                    .stream()
                    .map(NameDescriptionAbstract::getName)
                    .collect(Collectors.joining(","));
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }

    public static String refCatSchema(String dataSetKeyName){
        if (dataSetKeyName == null || dataSetKeyName.isBlank()){
            logger.error("Error in Jinjava function. Attribute 'dataSetKeyName' cannot be blank");
            throw new IllegalArgumentException("Attribute 'dataSetKeyName' can not be blank");
        }
        return  "{{dataSets['" + dataSetKeyName + "'].dataSourceKeyName~'.'~" +
                  "dataSets['" + dataSetKeyName + "'].databaseSchemaName}}";
    }

    public static String getTaskFullName() {
        JinjavaInterpreter interpreter = JinjavaInterpreter.getCurrent();
        if (interpreter == null) {
            throw new IllegalStateException("JinjavaInterpreter is not bound to the current thread");
        }

        Context context = interpreter.getContext();
        if (context == null) {
            throw new IllegalArgumentException("Jinjava context cannot be null");
        }

        Object idObj = context.get("id");
        if (idObj == null) throw new IllegalArgumentException("Property 'id' is missing");
        long id = (idObj instanceof Number) ? ((Number) idObj).longValue() : Long.parseLong(String.valueOf(idObj));

        Object tryNumObj = context.get("tryNum");
        if (tryNumObj == null) throw new IllegalArgumentException("Property 'tryNum' is missing");
        int tryNum = (tryNumObj instanceof Number) ? ((Number) tryNumObj).intValue() : Integer.parseInt(String.valueOf(tryNumObj));

        String scheduleKeyName = String.valueOf(context.get("scheduleKeyName"));
        String scenarioActKeyName = String.valueOf(context.get("scenarioActKeyName"));
        String name = String.valueOf(context.get("name"));

        Object targetDateTimeObj = context.get("targetDateTime");
        if (targetDateTimeObj == null) throw new IllegalArgumentException("Property 'targetDateTime' is missing");

        String formattedDate = String.valueOf(targetDateTimeObj)
                .replace("-", "")
                .replace(":", "")
                .replace(" ", "-");

        return String.format("%d-%d-%s-%s-%s-%s",
                id, tryNum, scheduleKeyName, scenarioActKeyName, name, formattedDate);
    }

}
