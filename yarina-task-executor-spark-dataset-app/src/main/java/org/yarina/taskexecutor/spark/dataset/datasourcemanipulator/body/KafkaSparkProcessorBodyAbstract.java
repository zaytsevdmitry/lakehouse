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
package org.yarina.taskexecutor.spark.dataset.datasourcemanipulator.body;

import org.apache.spark.sql.Column;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yarina.client.api.constant.SystemVarKeys;
import org.yarina.client.api.constant.Types;
import org.yarina.client.api.dto.configs.dataset.ColumnDTO;
import org.yarina.client.api.dto.configs.dataset.DataSetDTO;
import org.yarina.client.api.dto.configs.datasource.DataSourceDTO;
import org.yarina.client.api.dto.scheduler.tasks.ScheduledTaskDTO;
import org.yarina.client.api.dto.task.SourceConfDTO;
import org.yarina.client.api.exception.TaskConfigurationException;
import org.yarina.client.api.exception.TaskFailedException;
import org.yarina.client.rest.config.ConfigRestClientApi;
import org.yarina.jinja.java.JinJavaFactory;
import org.yarina.jinja.java.JinJavaUtils;
import org.yarina.spark.kafka.catalog.KafkaCatalogConfig;
import org.yarina.spark.kafka.catalog.KafkaTableCatalog;
import org.yarina.spark.kafka.catalog.KafkaTableSchema;
import org.yarina.taskexecutor.api.datasource.DataSourceManipulator;
import org.yarina.taskexecutor.api.datasource.DataSourceManipulatorFactory;
import org.yarina.taskexecutor.api.datasource.exception.ExecuteException;
import org.yarina.taskexecutor.api.factory.SQLTemplateFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.apache.spark.sql.functions.col;
import static org.apache.spark.sql.functions.lit;
import static org.apache.spark.sql.functions.monotonically_increasing_id;

/**
 * Common plumbing for the two Kafka-source processor bodies.
 *
 * <p>The class deliberately does not know who invoked it (scheduler or a streaming service). It only
 * receives the same {@link ScheduledTaskDTO} that every other {@code ProcessorBody} receives, plus the
 * shared {@link SparkSession}. Kafka topics are always accessed through the {@code yarina-spark-kafka-catalog}
 * DataSource V2 catalog; no {@code format("kafka")} calls are made here.
 *
 * <p>Kafka topics are <em>not</em> taken from a task argument. {@link ScheduledTaskDTO#getDataSetKeyName()}
 * points at the target dataset; its {@code sources} are resolved in {@link SourceConfDTO#getDataSets()}, and
 * only source datasets whose {@link DataSourceDTO#getDataSourceType()} is {@link Types.DataSourceType#KAFKA}
 * are ingested. There may be several such topics.
 *
 * <p>The target is always an Iceberg-like table processed with the configured {@code getMergeDML()} template.
 * Kafka targets are not supported by these bodies: Kafka can only be appended to with
 * {@code AppendSQLProcessorBody} / {@code INSERT INTO}.
 */
public abstract class KafkaSparkProcessorBodyAbstract extends SparkProcessorBodyAbstract {

    private static final String GLOBAL_TEMP_PREFIX = "global_temp.";
    private static final String ROW_ID = "__yarina_kafka_row_id";
    private static final String SOURCE_KEY_COLUMN_PREFIX = "__yarina_kafka_source_key";

    protected final ConfigRestClientApi configRestClientApi;
    protected final DataSourceManipulatorFactory dataSourceManipulatorFactory;
    protected final SQLTemplateFactory sqlTemplateFactory;
    private final Logger log = LoggerFactory.getLogger(this.getClass());

    /** A single Kafka topic dataset resolved from the target's {@code sources}. */
    protected static final class KafkaSource {
        private final String keyName;
        private final DataSetDTO dataSet;
        private final DataSourceDTO dataSource;
        private final String catalogName;
        private final String sourceTable;

        private KafkaSource(String keyName, DataSetDTO dataSet, DataSourceDTO dataSource,
                            String catalogName, String sourceTable) {
            this.keyName = keyName;
            this.dataSet = dataSet;
            this.dataSource = dataSource;
            this.catalogName = catalogName;
            this.sourceTable = sourceTable;
        }

        public String keyName() {
            return keyName;
        }

        public DataSetDTO dataSet() {
            return dataSet;
        }

        public DataSourceDTO dataSource() {
            return dataSource;
        }

        public String catalogName() {
            return catalogName;
        }

        /** Fully qualified catalog table used by the Spark reader. */
        public String sourceTable() {
            return sourceTable;
        }
    }

    /** All Kafka topics for one target plus the internal column used to separate them. */
    protected static final class KafkaSourceResolution {
        private final List<KafkaSource> sources;
        private final String sourceKeyColumn;

        private KafkaSourceResolution(List<KafkaSource> sources, String sourceKeyColumn) {
            this.sources = sources;
            this.sourceKeyColumn = sourceKeyColumn;
        }

        public List<KafkaSource> sources() {
            return sources;
        }

        public String sourceKeyColumn() {
            return sourceKeyColumn;
        }
    }

    private static final class Replacement {
        private final String candidate;
        private final String view;

        private Replacement(String candidate, String view) {
            this.candidate = candidate;
            this.view = view;
        }
    }

    protected KafkaSparkProcessorBodyAbstract(
            ConfigRestClientApi configRestClientApi,
            SparkSession sparkSession,
            DataSourceManipulatorFactory dataSourceManipulatorFactory,
            SQLTemplateFactory sqlTemplateFactory) {
        super(configRestClientApi, sparkSession, dataSourceManipulatorFactory, sqlTemplateFactory);
        this.configRestClientApi = configRestClientApi;
        this.dataSourceManipulatorFactory = dataSourceManipulatorFactory;
        this.sqlTemplateFactory = sqlTemplateFactory;
    }

    protected Logger log() {
        return log;
    }

    /** Task arguments, never {@code null}. */
    protected Map<String, String> args(ScheduledTaskDTO task) throws TaskConfigurationException {
        if (task == null) {
            throw new TaskConfigurationException("ScheduledTaskDTO is required");
        }
        Map<String, String> args = task.getTaskProcessorArgs();
        return args == null ? Map.of() : args;
    }

    protected String requiredArg(Map<String, String> args, String key, String description)
            throws TaskConfigurationException {
        String value = args.get(key);
        if (value == null || value.isBlank()) {
            throw new TaskConfigurationException(
                    "Missing required taskProcessorArgs['" + key + "'] (" + description + ")");
        }
        return value.trim();
    }

    protected Long optionalLongArg(Map<String, String> args, String key, String description)
            throws TaskConfigurationException {
        String value = args.get(key);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            if (parsed <= 0) {
                throw new TaskConfigurationException(
                        "taskProcessorArgs['" + key + "'] (" + description + ") must be positive, got " + value);
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new TaskConfigurationException(
                    "Invalid long value for taskProcessorArgs['" + key + "'] (" + description + "): " + value, e);
        }
    }

    /** Inject the already-owned configuration client into catalog instances created by Spark. */
    protected void bindConfigRestClientApi() {
        KafkaCatalogConfig.setConfigRestClientApi(configRestClientApi);
    }

    /** Build the target manipulator using the very same template/config mechanism as other SQL bodies. */
    protected DataSourceManipulator targetManipulator(ScheduledTaskDTO task) throws TaskConfigurationException {
        return getTargetDataSourceManipulator(task);
    }

    /**
     * Resolve every Kafka topic dataset declared by the target dataset.
     *
     * <p>{@code ScheduledTaskDTO.dataSetKeyName} identifies the target. It must be present in
     * {@code SourceConfDTO.dataSets}. Every key of {@code target.sources} is then looked up in the same
     * map; its {@code dataSourceKeyName} is resolved in {@code SourceConfDTO.dataSources}, and only
     * datasources with {@code dataSourceType = kafka} are kept. Non-Kafka sources are ignored.
     */
    protected KafkaSourceResolution resolveKafkaSources(SourceConfDTO sourceConf, ScheduledTaskDTO task)
            throws TaskConfigurationException {
        String targetKey = task == null ? null : task.getDataSetKeyName();
        if (targetKey == null || targetKey.isBlank()) {
            throw new TaskConfigurationException("ScheduledTaskDTO.dataSetKeyName (target dataset) is required");
        }
        targetKey = targetKey.trim();
        if (sourceConf == null) {
            throw new TaskConfigurationException(
                    "SourceConfDTO for target dataset '" + targetKey + "' was not found in configuration");
        }
        DataSetDTO target = sourceConf.getDataSets().get(targetKey);
        if (target == null) {
            throw new TaskConfigurationException("Target dataset '" + targetKey + "' was not found in SourceConfDTO.dataSets");
        }
        Map<String, ?> declaredSources = target.getSources();
        if (declaredSources == null || declaredSources.isEmpty()) {
            throw new TaskConfigurationException("Target dataset '" + targetKey + "' declares no sources");
        }

        List<String> sourceKeys = new ArrayList<>(declaredSources.keySet());
        sourceKeys.sort(Comparator.naturalOrder());

        Map<String, DataSetDTO> configuredDataSets = sourceConf.getDataSets();
        Map<String, DataSourceDTO> configuredDataSources = sourceConf.getDataSources() == null
                ? Map.of() : sourceConf.getDataSources();

        List<KafkaSource> kafkaSources = new ArrayList<>();
        for (String sourceKey : sourceKeys) {
            DataSetDTO dataSet = configuredDataSets.get(sourceKey);
            if (dataSet == null) {
                throw new TaskConfigurationException("Source dataset '" + sourceKey + "' of target '" + targetKey
                        + "' was not found in SourceConfDTO.dataSets");
            }
            String dataSourceKey = dataSet.getDataSourceKeyName();
            if (dataSourceKey == null || dataSourceKey.isBlank()) {
                throw new TaskConfigurationException("Source dataset '" + sourceKey + "' has no dataSourceKeyName");
            }
            DataSourceDTO dataSource = configuredDataSources.get(dataSourceKey);
            if (dataSource == null) {
                dataSource = lookupDataSource(dataSourceKey);
            }
            if (dataSource == null) {
                throw new TaskConfigurationException("DataSourceDTO '" + dataSourceKey + "' of source dataset '"
                        + sourceKey + "' was not found in configuration");
            }
            if (!Types.DataSourceType.KAFKA.equals(dataSource.getDataSourceType())) {
                log.debug("Ignoring source dataset '{}': datasource '{}' has dataSourceType={} (not kafka)",
                        sourceKey, dataSourceKey, dataSource.getDataSourceType());
                continue;
            }
            if (dataSet.getTableName() == null || dataSet.getTableName().isBlank()) {
                throw new TaskConfigurationException("Kafka source dataset '" + sourceKey + "' has no tableName");
            }
            String catalogName = kafkaCatalogName(dataSource);
            validateNoSyntheticColumnCollision(sourceKey, dataSet);
            kafkaSources.add(new KafkaSource(
                    sourceKey, dataSet, dataSource, catalogName, sourceTable(dataSet, catalogName)));
        }

        if (kafkaSources.isEmpty()) {
            throw new TaskConfigurationException("Target dataset '" + targetKey
                    + "' declares no source with dataSourceType=kafka");
        }
        log.info("Resolved {} Kafka topic(s) for target {}: {}", kafkaSources.size(), targetKey,
                kafkaSources.stream().map(KafkaSource::sourceTable).toList());
        return new KafkaSourceResolution(kafkaSources, sourceKeyColumn(kafkaSources));
    }

    private DataSourceDTO lookupDataSource(String dataSourceKey) {
        try {
            return configRestClientApi.getDataSourceDTO(dataSourceKey);
        } catch (RuntimeException e) {
            log.debug("Cannot load DataSourceDTO '{}' from the config client", dataSourceKey, e);
            return null;
        }
    }

    private void validateNoSyntheticColumnCollision(String key, DataSetDTO dataSet)
            throws TaskConfigurationException {
        Set<String> reserved = new HashSet<>();
        for (String name : KafkaTableSchema.SYNTHETIC_COLUMN_NAMES) {
            reserved.add(name.toLowerCase(Locale.ROOT));
        }
        for (ColumnDTO column : dataSet.getColumnSchema()) {
            if (column.getName() != null && reserved.contains(column.getName().toLowerCase(Locale.ROOT))) {
                throw new TaskConfigurationException("Kafka source dataset '" + key
                        + "' declares column '" + column.getName()
                        + "' which conflicts with a read-only broker metadata column of the catalog");
            }
        }
    }

    /** Internal column used only to route a unioned streaming batch back to its source topic. */
    private String sourceKeyColumn(List<KafkaSource> sources) {
        Set<String> used = new HashSet<>();
        for (String name : KafkaTableSchema.SYNTHETIC_COLUMN_NAMES) {
            used.add(name.toLowerCase(Locale.ROOT));
        }
        for (KafkaSource source : sources) {
            for (ColumnDTO column : source.dataSet().getColumnSchema()) {
                if (column.getName() != null) {
                    used.add(column.getName().toLowerCase(Locale.ROOT));
                }
            }
        }
        String candidate = SOURCE_KEY_COLUMN_PREFIX;
        while (used.contains(candidate)) {
            candidate = candidate + "_";
        }
        return candidate;
    }

    /**
     * The Kafka catalog name is {@link DataSourceDTO#getKeyName()} of the datasource whose
     * {@link DataSourceDTO#getDataSourceType()} is {@link Types.DataSourceType#KAFKA}.
     * Spark must register {@code spark.sql.catalog.<that key>} with {@link KafkaTableCatalog}.
     * The name is never supplied by task arguments.
     */
    protected String kafkaCatalogName(DataSourceDTO dataSource) throws TaskConfigurationException {
        if (dataSource == null || !Types.DataSourceType.KAFKA.equals(dataSource.getDataSourceType())) {
            throw new TaskConfigurationException("Kafka catalog name requires a DataSourceDTO with dataSourceType=kafka");
        }
        String catalogName = dataSource.getKeyName();
        if (catalogName == null || catalogName.isBlank()) {
            throw new TaskConfigurationException("Kafka DataSourceDTO has no keyName; it defines the catalog name");
        }
        return catalogName.trim();
    }

    /**
     * Fully qualified catalog table to read from. The table identifier is the source dataset's key,
     * because the catalog resolves metadata through {@code getDataSetDTO(keyName)}. The dataset's
     * {@code tableName} is the physical Kafka topic and is used by the catalog internally.
     */
    protected String sourceTable(DataSetDTO source, String catalogName) {
        String keyName = source.getKeyName() == null || source.getKeyName().isBlank()
                ? source.getTableName() : source.getKeyName();
        return catalogName + "." + keyName;
    }

    /** Attach the source topic key to a stream/batch so several topics can share one query. */
    protected Dataset<Row> tagSource(Dataset<Row> batch, String sourceKeyColumn, String sourceKey) {
        return batch.withColumn(sourceKeyColumn, lit(sourceKey));
    }

    /**
     * Union tagged streams. {@code unionByName(..., true)} fills missing columns with nulls, so topic
     * datasets with overlapping but not identical schemas can be processed together. Columns with the
     * same name must be union-compatible.
     */
    protected Dataset<Row> unionSources(List<Dataset<Row>> batches) throws TaskConfigurationException {
        if (batches == null || batches.isEmpty()) {
            throw new TaskConfigurationException("No Kafka source batches to union");
        }
        Dataset<Row> result = batches.get(0);
        for (int i = 1; i < batches.size(); i++) {
            result = result.unionByName(batches.get(i), true);
        }
        return result;
    }

    /** Split a tagged batch into one DataFrame per source topic, removing the internal column. */
    protected Map<String, Dataset<Row>> splitBatches(
            Dataset<Row> taggedBatch, List<KafkaSource> sources, String sourceKeyColumn) {
        Map<String, Dataset<Row>> result = new LinkedHashMap<>();
        for (KafkaSource source : sources) {
            result.put(source.keyName(), taggedBatch
                    .filter(col(sourceKeyColumn).equalTo(lit(source.keyName())))
                    .drop(sourceKeyColumn));
        }
        return result;
    }

    /**
     * Build a global temp view name. A single topic keeps the documented base name; several topics get
     * a deterministic per-source suffix.
     */
    protected String batchViewName(String base, String sourceKey, int index, int sourceCount) {
        if (sourceCount <= 1) {
            return base;
        }
        String suffix = sourceKey == null ? "source" : sourceKey.replaceAll("[^A-Za-z0-9_]", "_");
        if (suffix.isEmpty()) {
            suffix = "source";
        }
        return base + "_" + suffix + "_" + (index + 1);
    }

    /**
     * Register a batch as a SQL view so that model scripts can reference it.
     *
     * <p>A <em>global</em> temp view is required here: {@code foreachBatch} callbacks execute on the
     * streaming query thread with a cloned SparkSession, while {@code SparkExecuteUtilsImpl} runs the
     * rendered MERGE on the driver session captured by the manipulator factory. Session-local temp
     * views are not shared between those sessions; global temp views are visible from every session
     * of the same SparkContext as {@code global_temp.<name>}.
     *
     * @return the fully qualified SQL name to use in rendered scripts
     */
    protected String registerBatchView(Dataset<Row> batch, String viewName) {
        batch.createOrReplaceGlobalTempView(viewName);
        return GLOBAL_TEMP_PREFIX + viewName;
    }

    /** Drop previously registered global batch views (best effort). */
    protected void dropBatchViews(Collection<String> qualifiedViewNames) {
        if (qualifiedViewNames == null) {
            return;
        }
        for (String qualifiedViewName : qualifiedViewNames) {
            if (qualifiedViewName == null || !qualifiedViewName.startsWith(GLOBAL_TEMP_PREFIX)) {
                continue;
            }
            try {
                getSparkSession().sql("DROP VIEW IF EXISTS " + qualifiedViewName);
            } catch (RuntimeException e) {
                log.warn("Could not drop batch view {}", qualifiedViewName, e);
            }
        }
    }

    /**
     * Render the target model script against the temp views and execute the configured MERGE DML.
     *
     * <p>Pre-scripts are executed first (they may prepare data used by the main script), then the
     * main script is injected into the {@code {{ script }}} variable of {@code getMergeDML()}. Every
     * rendered source reference is replaced with the corresponding topic's temp view, so the MERGE
     * reads only the current batches rather than the whole Kafka topics again.
     *
     * @return the number of rows in the processed batches (before MERGE)
     */
    protected long executeMerge(
            ScheduledTaskDTO task,
            SourceConfDTO sourceConf,
            DataSourceManipulator targetManipulator,
            List<KafkaSource> sources,
            Map<String, String> qualifiedViewsBySourceKey)
            throws TaskConfigurationException, TaskFailedException {
        String targetKey = task.getDataSetKeyName();
        for (KafkaSource source : sources) {
            if (!qualifiedViewsBySourceKey.containsKey(source.keyName())) {
                throw new TaskConfigurationException("No batch temp view registered for Kafka source '"
                        + source.keyName() + "'");
            }
        }
        String model = configRestClientApi.getDataSetModelScript(targetKey);
        if (model == null || model.isBlank()) {
            throw new TaskConfigurationException("Empty model script for target dataset '" + targetKey + "'");
        }
        List<String> commands = Arrays.asList(model.split(SystemVarKeys.SCRIPT_DELIMITER));
        String mainScript = commands.get(commands.size() - 1);
        List<String> preScripts = commands.subList(0, commands.size() - 1);

        JinJavaUtils jinja = renderContext(task, sourceConf, sources);
        String renderedMain = replaceSourceRefs(jinja.render(mainScript), jinja, sources, qualifiedViewsBySourceKey);

        for (String preScript : preScripts) {
            String renderedPre = replaceSourceRefs(jinja.render(preScript), jinja, sources, qualifiedViewsBySourceKey);
            log.info("Executing model pre-script for {}", targetKey);
            try {
                targetManipulator.executeUtils().execute(renderedPre);
            } catch (ExecuteException e) {
                throw new TaskFailedException(e);
            }
        }

        String mergeTemplate = targetManipulator.sqlTemplateResolver().getMergeDML();
        Map<String, Object> localContext = Map.of(SystemVarKeys.SCRIPT, renderedMain);
        log.info("Executing MERGE into {} from {} Kafka batch view(s)", targetKey, qualifiedViewsBySourceKey.size());
        try {
            targetManipulator.executeUtils().execute(mergeTemplate, localContext);
        } catch (ExecuteException e) {
            throw new TaskFailedException(e);
        }
        return rowCount(qualifiedViewsBySourceKey.values());
    }

    private long rowCount(Collection<String> qualifiedViews) {
        long total = 0;
        for (String view : qualifiedViews) {
            total += getSparkSession().sql("SELECT COUNT(*) FROM " + view).collectAsList().get(0).getLong(0);
        }
        return total;
    }

    private JinJavaUtils renderContext(
            ScheduledTaskDTO task, SourceConfDTO sourceConf, List<KafkaSource> sources)
            throws TaskConfigurationException {
        SourceConfDTO renderConf = sourceConf;
        if (renderConf == null) {
            renderConf = configRestClientApi.getSourceConfDTO(task.getDataSetKeyName());
        }
        if (renderConf != null) {
            boolean needsCopy = false;
            for (KafkaSource source : sources) {
                String key = source.dataSet().getKeyName();
                if (key != null && !renderConf.getDataSets().containsKey(key)) {
                    needsCopy = true;
                    break;
                }
            }
            if (needsCopy) {
                SourceConfDTO copy = new SourceConfDTO();
                copy.setTargetDataSetKeyName(renderConf.getTargetDataSetKeyName());
                copy.setDataSources(new HashMap<>(renderConf.getDataSources()));
                copy.setDataSets(new HashMap<>(renderConf.getDataSets()));
                for (KafkaSource source : sources) {
                    String key = source.dataSet().getKeyName();
                    if (key != null) {
                        copy.getDataSets().put(key, source.dataSet());
                    }
                    if (source.dataSource().getKeyName() != null) {
                        copy.getDataSources().put(source.dataSource().getKeyName(), source.dataSource());
                    }
                }
                renderConf = copy;
            }
        }
        try {
            Map<String, String> globalVars = configRestClientApi.getGlobalVars();
            return JinJavaFactory.getJinJavaUtils(
                    new HashMap<>(globalVars == null ? Map.of() : globalVars), renderConf, task);
        } catch (Exception e) {
            throw new TaskConfigurationException("Cannot build SQL render context for task " + task.getName(), e);
        }
    }

    /**
     * Replace rendered {@code ref}/{@code refCat} occurrences of every Kafka source with its temp view.
     * Longest candidates are replaced first so fully qualified names win over short ones.
     */
    protected String replaceSourceRefs(
            String sql,
            JinJavaUtils jinja,
            List<KafkaSource> sources,
            Map<String, String> qualifiedViewsBySourceKey) throws TaskConfigurationException {
        if (sql == null || sql.isBlank() || sources == null || sources.isEmpty()) {
            return sql;
        }
        List<Replacement> replacements = new ArrayList<>();
        Map<String, String> seenCandidates = new HashMap<>();
        for (KafkaSource source : sources) {
            String view = qualifiedViewsBySourceKey.get(source.keyName());
            if (view == null) {
                throw new TaskConfigurationException("No batch temp view registered for Kafka source '"
                        + source.keyName() + "'");
            }
            String refKey = source.dataSet().getKeyName() == null ? source.keyName() : source.dataSet().getKeyName();
            addRenderedCandidate(replacements, seenCandidates, jinja, "refCat", refKey, view);
            addRenderedCandidate(replacements, seenCandidates, jinja, "ref", refKey, view);
            if (!source.keyName().equals(refKey)) {
                addRenderedCandidate(replacements, seenCandidates, jinja, "refCat", source.keyName(), view);
                addRenderedCandidate(replacements, seenCandidates, jinja, "ref", source.keyName(), view);
            }

            String dataSource = source.dataSet().getDataSourceKeyName();
            String schema = source.dataSet().getDatabaseSchemaName();
            String table = source.dataSet().getTableName();
            if (dataSource != null && schema != null && table != null) {
                addCandidate(replacements, seenCandidates, dataSource + "." + schema + "." + table, view);
            }
            if (source.catalogName() != null && schema != null && table != null
                    && !source.catalogName().equals(dataSource)) {
                addCandidate(replacements, seenCandidates, source.catalogName() + "." + schema + "." + table, view);
            }
            if (schema != null && table != null) {
                addCandidate(replacements, seenCandidates, schema + "." + table, view);
            }
            if (table != null) {
                addCandidate(replacements, seenCandidates, table, view);
            }
        }

        replacements.sort(Comparator.comparingInt((Replacement r) -> r.candidate.length()).reversed());
        String result = sql;
        for (Replacement replacement : replacements) {
            result = replaceIgnoreCase(result, replacement.candidate, replacement.view);
            result = replaceIgnoreCase(result, quoteIdentifier(replacement.candidate),
                    quoteIdentifier(replacement.view));
        }
        return result;
    }

    private void addRenderedCandidate(
            List<Replacement> replacements,
            Map<String, String> seenCandidates,
            JinJavaUtils jinja,
            String function,
            String key,
            String view) throws TaskConfigurationException {
        try {
            String rendered = jinja.render("{{ " + function + "('" + key + "') }}");
            if (rendered != null && !rendered.isBlank()) {
                addCandidate(replacements, seenCandidates, rendered.trim(), view);
            }
        } catch (RuntimeException e) {
            log.debug("Cannot render {}('{}') for source replacement", function, key, e);
        }
    }

    private void addCandidate(
            List<Replacement> replacements, Map<String, String> seenCandidates, String candidate, String view)
            throws TaskConfigurationException {
        if (candidate == null || candidate.isBlank()) {
            return;
        }
        String value = candidate.trim();
        String normalized = value.toLowerCase(Locale.ROOT);
        String existing = seenCandidates.putIfAbsent(normalized, view);
        if (existing != null) {
            if (!existing.equals(view)) {
                throw new TaskConfigurationException("Ambiguous source reference '" + value
                        + "' resolves to different Kafka batch views; check source dataset names");
            }
            return;
        }
        replacements.add(new Replacement(value, view));
    }

    private String quoteIdentifier(String identifier) {
        return "`" + identifier.replace(".", "`.`") + "`";
    }

    private String replaceIgnoreCase(String sql, String target, String replacement) {
        if (target == null || target.isEmpty()) {
            return sql;
        }
        String pattern = "(?<![A-Za-z0-9_$])" + Pattern.quote(target) + "(?![A-Za-z0-9_$])";
        return sql.replaceAll(pattern, Matcher.quoteReplacement(replacement));
    }

    /**
     * Enforce {@code maxBytesPerTrigger} on a micro-batch. The catalog exposes the read-only column
     * {@code valueSize}; rows are taken in their natural order until the byte budget is exhausted.
     * A temporary row id is used instead of Kafka offsets because offsets are per-partition and not unique.
     */
    protected Dataset<Row> limitByBytes(Dataset<Row> batch, Long maxBytesPerTrigger) {
        if (maxBytesPerTrigger == null || maxBytesPerTrigger <= 0) {
            return batch;
        }
        Dataset<Row> withId = batch.withColumn(ROW_ID, monotonically_increasing_id());
        List<Row> meta = withId.select(col(ROW_ID), col(KafkaTableSchema.COLUMN_VALUE_SIZE)).collectAsList();
        long total = 0;
        List<Long> kept = new ArrayList<>();
        for (Row row : meta) {
            long size = row.getLong(1);
            if (total + size > maxBytesPerTrigger) {
                break;
            }
            total += size;
            kept.add(row.getLong(0));
        }
        if (kept.size() == meta.size()) {
            log.info("maxBytesPerTrigger={} bytes: keeping all {} rows ({} bytes)",
                    maxBytesPerTrigger, meta.size(), total);
            return batch;
        }
        log.info("maxBytesPerTrigger={} bytes: keeping {}/{} rows ({} bytes)",
                maxBytesPerTrigger, kept.size(), meta.size(), total);
        return withId
                .filter(col(ROW_ID).isin(kept.toArray(new Object[0])))
                .drop(ROW_ID);
    }

    /** Broker-timestamp filter. {@code start} is inclusive, {@code end} is exclusive. */
    protected Dataset<Row> filterByBrokerTimestamp(
            Dataset<Row> batch, String timestampColumn, java.time.OffsetDateTime start, java.time.OffsetDateTime end) {
        Column ts = col(timestampColumn);
        java.sql.Timestamp from = java.sql.Timestamp.from(start.toInstant());
        java.sql.Timestamp to = java.sql.Timestamp.from(end.toInstant());
        return batch.filter(ts.geq(org.apache.spark.sql.functions.lit(from))
                .and(ts.lt(org.apache.spark.sql.functions.lit(to))));
    }
}
