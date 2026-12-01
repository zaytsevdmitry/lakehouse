# Project Feature Registry (based on documentation)

This registry is compiled from repository Markdown documentation (excluding `doc-ru/` mirrors, `node_modules/`, and pure build instructions). It reflects the state after tag **1.1.1** (including 1.2.0 / Unreleased changes).

Structure:
- **Platform-wide** sections describe cross-cutting concepts documented in root `doc/` and `doc-ru/`.
- **Modules** correspond only to repository subprojects listed below. There is no subdivision inside a module section.

---

## Platform-wide: Yarina platform (metadata-driven data management)
*Source files: `./README.md`, `./README_ru.md`, `./CHANGELOG.md`, `./doc/system_design/system_design.md`*

- **Metadata-driven ETL/ELT pipelines**: a universal pipeline instead of custom code per source — data structures and transformation rules are changed by editing external configurations (SQL/JSON) without rewriting code.
- **Single source of truth for metadata**: centralized metadata (datasources, datasets, schedules, scenarios, quality metrics) enables data lineage, access control, and compliance.
- **Intelligent automation**: metadata drives automatic transformations and event-oriented processes.
- **Service composition**: config-svc, scheduler-svc, task-executor-svc, state-svc, Spark applications (dataset/DQ), UI, CLI, task-proxy-for-spark, security (Keycloak, OpenBao), Docker/K8s deployment.
- **Full configuration → task cycle**: publish changes → build task → queue → lock → LOCKED → execute → SUCCESS → heartbeat/release.
- **Open question**: orphan lock when a schedule is deleted (`./doc-ru/questions.md`).

## Platform-wide: Entity model
*Source files: `./doc/entities_design/entities_design.md`*

- **Core entities**: NameSpace, DataSource/DataSourceSvcItem/Driver, DataSet (schema/table/endpoint, columnSchema, constraints, sources, properties, partitionStmt), SQLTemplate, Schedule, TemplateScenarioAct/TemplateTask/TemplateTaskEdge, ScenarioAct/ScenarioActTask/ScenarioActEdge, TaskExecutionServiceGroup, Script/ScriptReference, QualityMetricsConf.
- **Logical dependencies**: script → dataset/sqlTemplate/quality-metric; scenarioActTemplate → schedule; taskExecutionService → scenarioActTemplate; dataset → schedule/quality-metric; dataSource → dataset; sqlTemplate → driver/datasource/dataset.
- **Domain-aware model**: configuration domain is an isolation unit; constructs loaded from a domain receive `domainKeyName` as ownership attribute while `keyName` remains the global primary key. Domain is not written in YAML and is derived from repository layout.

## Platform-wide: Domains and repositories
*Source files: `./yarina-domain-api/doc/readme.md`, `./yarina-config-svc/doc/content_configuration/domains.md`, `./yarina-ui-svc/doc/readme.md`, `./yarina-scheduler-svc/doc/readme.md`, `./yarina-task-executor-svc/doc/readme.md`*

- **Domain = isolation unit = Git repository**: each domain owns its repository, is fetched/applied independently; `domainKeyName` is stamped on loaded constructs and always overrides parsed DTO value.
- **Domain tree**: nested domains in `yarina.domains.<name>.domains`, depth-first traversal; parent applied before children; `priority` ascending, missing priority last; nesting affects failure propagation, not storage.
- **Global `keyName`**: primary key remains global; the same `keyName` cannot exist in two domains.
- **Isolation rules**: Schedule may reference only datasets of its own domain; REST cannot overwrite a construct of one domain with another (`DomainConflictException` → 409); removing a file from repository removes `isVcsManaged`, not the construct. `SQLTemplate` is not domain-stamped; domain is derived from referencing Driver/Task.
- **Cross-service behavior**: config-svc syncs domains from Git; ui-svc creates workspaces/reviews per domain; scheduler-svc rejects publishing when schedule domain is not allowed by task execution group (`CONF_ERROR`, nothing sent to Kafka); task-executor-svc applies per-domain/per-datasource `service-properties` overrides on execution path.

## Platform-wide: Security
*Source files: `./doc/security/security.md`*

- **Single IdP (Keycloak)**: realm `yarina`, OAuth2/OIDC/JWT; domain roles `<domain>:VIEWER`/`EDITOR`/`CONTROL` and global `WORKSPACE_ADMIN`; UI and internal service clients.
- **Service-to-service security**: backend services as OAuth2 Resource Servers (JWKS validation), user JWT relay or `client_credentials` for background processing; health/actuator/OpenAPI whitelist; security can be disabled.
- **UI/BFF**: authorization code flow, HTTP session (JSESSIONID), CSRF (XSRF-TOKEN).
- **Spark application authorization**: drivers authenticate via `client_credentials` for callbacks; secrets/tokens not passed as task args; Spark log redaction.
- **Connection secrets**: DB passwords and S3 keys resolved at runtime from OpenBao/Vault or Yandex Cloud Lockbox; secure `JDBCTableCatalog`; 5 min TTL cache; backward compatibility.
- **Audit**: `AuditLoggingFilter` writes structured JSON per request (User ID, Username, Method, URI, status); service accounts logged as `system`, user-initiated BFF actions logged under real Keycloak username.

---

## Modules

## Module: yarina-airflow-integration
*Source files: `./yarina-airflow-integration/README.md`, `./yarina-airflow-integration/doc/installation.md`, `./yarina-airflow-integration/doc/configuration.md`*

- **Two integrations**: interval state lifecycle (`check dependencies → LOCK → ETL → SUCCESS/unlock`) and asynchronous Spark submission through `yarina-task-proxy-for-spark` (`create → poll status → FINISHED`).
- **Separate Airflow 2.x / 3.x plugin trees**: intentionally duplicated code; copy exactly one variant to `$AIRFLOW_HOME/plugins`; only external dependency is `apache-airflow-providers-http`.
- **Hooks**: `YarinaBaseHook` (OAuth2 `client_credentials`, JSON headers, timeouts, sanitized extras, unified HTTP errors), `YarinaStateHook`, `YarinaConfigHook`, `YarinaSparkProxyHook`.
- **Operators**: `YarinaStateCheckOperator` (1:1 with `DependencyCheckStateTaskProcessor`), `YarinaStateLockOperator`/`YarinaStateUnlockOperator` (including `force_unlock`), `YarinaSparkSubmitOperator` (XCom `spark_submission_id`, poll to `FINISHED`, fail on `FAILED`/`KILLED`/timeout).
- **Delivery**: default connections/Keycloak realm, DAG templates for both Airflow majors, unit/lifecycle tests with in-memory state-svc emulator, EN/RU docs, CI workflow, demo compose service. Spark operator does not call `/kill`, `/killall`, `/clear`.

## Module: yarina-cli
*Source files: `./yarina-cli/doc/commandline.MD`*

- **Interactive command-line client** for managing Yarina metadata via `yarina-config-rest-client` and scheduler operations via `yarina-scheduler-rest-client`.
- **Spring Boot non-web mode** with configurable config/scheduler service URLs.
- **Interactive command format**: commands entered with `/` delimiter; supports service management operations (show/exit and metadata/scheduler commands exposed by the CLI).

## Module: yarina-common
*Source files: Maven module `yarina-common`*

- **Shared common library**: DTOs, constants, base models/utilities and contracts reused across Yarina services and clients.

## Module: yarina-common-health
*Source files: Maven module `yarina-common-health`*

- **Shared health utilities**: common health-check/support components used by services for readiness/liveness and service status integration.

## Module: yarina-common-rest-client
*Source files: Maven module `yarina-common-rest-client`*

- **Base REST client infrastructure**: shared HTTP/REST client support, common configuration and error handling for Yarina REST client modules.

## Module: yarina-common-test
*Source files: Maven module `yarina-common-test`*

- **Shared test utilities**: common test fixtures/helpers used by Yarina modules for unit/integration testing.

## Module: yarina-config-rest-client
*Source files: Maven module `yarina-config-rest-client`*

- **Config service REST client**: Java client for `yarina-config-svc` API, used by CLI, scheduler, task executor, UI and other integrations.

## Module: yarina-config-svc
*Source files: `./yarina-config-svc/doc/readme.md`, `./yarina-config-svc/doc/content_configuration/*.md`, `./yarina-config-svc/doc/vcs/vcs_for_developers.md`*

- **Single source of truth for metadata**: CRUD storage in PostgreSQL (`yarina_config`) with REST API `/v1_0/configs`; used by scheduler-svc, task-executor-svc, state-svc.
- **Configuration publishing**: transaction outbox to Kafka `configuration_changes` (`ConfigurationChangeDTO`, SAVE/DELETE, initial broadcast on startup).
- **Composite/effective endpoints**: effective schedule configuration, task configuration, merged dataset scripts, sources slice, composite objects by key.
- **Metadata model management**: NameSpace, Driver (SQL dialect templates), DataSource, DataSet (model fragments, columnSchema, constraints, sources, properties, partitionStmt), data lineage, Quality metric, Scenario act template, Schedule, Scripts/script references/collections, SQL template, Task executor service group, Task.
- **VCS/GitOps**: Git as source of truth, Kubernetes-style YAML/JSON, periodic pull/diff/sync in one transaction; `VcsClient`/`GitVcsClient` (JGit), `GitOpsYamlParser` + `ConfigurationProduceResolver` SPI; `isVcsManaged` ownership, REST 409 for managed constructs, unmanage on file removal; read-only VCS logs/object logs REST.
- **Domain-aware sync**: domains from `yarina-domain-api`, per-domain Git repos/credentials, `domainKeyName` stamping, isolation checks, domain conflict 409 handling.
- **Security and audit**: Keycloak OAuth2/JWT resource server, `client_credentials`, `AuditLoggingFilter`, health `/healthz`/`/readyz`.

## Module: yarina-credential-providers-jdbc
*Source files: `./yarina-credential-providers-jdbc/pom.xml`, `./doc/security/security.md`*

- **Lightweight JDBC secret providers** for OpenBao/Vault and Yandex Cloud Lockbox, shared by Spark credential provider module and Yarina services; no Spring dependency.
- **Runtime secret resolution contract** for JDBC connections, including usage in `JdbcConnectionFactory` outside Spark.

## Module: yarina-credential-providers-spark
*Source files: `./yarina-credential-providers-spark/doc/README.md`, `./doc/security/security.md`*

- **Dynamic runtime secrets for Spark 3.5.x** on Driver and Executors without Spring: JDBC passwords and S3 keys instead of hardcoded config.
- **Providers**: OpenBao/HashiCorp Vault (`VAULT_TOKEN` or Kubernetes ServiceAccount JWT) and Yandex Cloud Lockbox (Instance Metadata or authorized key file).
- **Secure Spark integration**: `YarinaSecureJDBCTableCatalog` strips security options before base catalog; S3A providers `BaoS3CredentialsProvider`, `YcLockboxS3CredentialsProvider`; in-memory 5 min TTL cache; `YarinaSecurityContext` for distributed closures; log redaction.

## Module: yarina-domain-api
*Source files: `./yarina-domain-api/doc/readme.md`*

- **Shared domain model**: `yarina.domains.<name>` namespace, `DomainSettings`, `GitProperties`, `GitCredentialsSettings`; normalized names, case-collision startup error, tree traversal (`rootDomains`/`nestedDomains`/`orderedDomains`).
- **Per-domain Git access**: `DomainVcsSpec`, `DomainVcsFactory`, `VcsClient` SPI with `GitVcsClient` (JGit); `clientFor` for persistent read clones, `repositoryFor` for transient clones/review; per-domain credentials, no merge/global account.
- **Repository layout (`DomainLayout`)**: supports flat single-domain repos and multi-domain containers `domains/<name>/`; positive container detection prevents mis-scoping flat repos that have a business `domains/` folder; same rule for snapshot scoping and review expansion.

## Module: yarina-jinjava
*Source files: Maven module `yarina-jinjava`*

- **Jinjava templating support**: shared templating utilities/extensions used by Yarina services for SQL/script/configuration rendering (e.g., interval boundaries, `refCat`, dynamic fragments).

## Module: yarina-scheduler-rest-client
*Source files: Maven module `yarina-scheduler-rest-client`*

- **Scheduler service REST client**: Java client for `yarina-scheduler-svc` API, used by UI/CLI/integrations for schedules, tasks, locks and control operations.

## Module: yarina-scheduler-svc
*Source files: `./yarina-scheduler-svc/doc/readme.md`, `./yarina-scheduler-svc/doc/scheduling/Scheduling.md`, `./yarina-scheduler-svc/doc/restapi.md`*

- **Schedule registration and lifecycle**: consumes `configuration_changes` (Schedule SAVE), builds schedule instances by `intervalExpression`; statuses NEW → RUNNING → SUCCESS/FAILED; `enabled` controls creation/processing.
- **Scenario/task orchestration**: creates scenario/task instances, tracks statuses, parameterizes intervals via Jinjava, resolves dependencies through `scenarioActEdges` and `dagEdges`.
- **Queue, locks, retries**: publishes tasks to Kafka `scheduled_task_msg`; lock/heartbeat/release protocol; automatic retries with delay/retry limits.
- **Domain-aware publishing**: schedule domain checked against task execution group `allowedDomains ∪ {domainKeyName}`; mismatch produces `CONF_ERROR` and no Kafka publish.
- **REST API, security, audit**: schedule/task/lock endpoints, `SchedulerRestClientApi`, Keycloak OAuth2/JWT, `client_credentials`, audit logging.

## Module: yarina-spark-kafka-catalog
*Source files: `./yarina-spark-kafka-catalog/doc/README.md`*

- **Kafka as Spark DataSource V2 catalog**: Kafka topics exposed as Spark tables; table name is `DataSetDTO.keyName`, physical topic is `DataSetDTO.tableName` (or keyName fallback); read/write only catalog.
- **Metadata-driven schema/connection**: schema from `DataSetDTO.columnSchema`, connection from Kafka `DataSourceDTO` (`service.host/port` or `bootstrap.servers`, `service.properties`).
- **Reading**: batch and micro-batch streaming via Kafka client API; `startingOffsets`/`endingOffsets`, `maxOffsetsPerTrigger`; batch broker time index `startingTimestamp`/`endingTimestamp` resolved by `KafkaConsumer.offsetsForTimes` as `[start, end)`.
- **Writing**: V2 append/streaming write, JSON values, optional `key.column`, `value.format=json`, topic override, producer options, `ACCEPT_ANY_SCHEMA`.
- **Synthetic broker columns**: read-only `timestamp`, `offset`, `valueSize`; not parsed from JSON, excluded from writes, protected from collisions.
- **Secrets, caching, config**: `SecretProvider` resolves JAAS password only at client creation; provider keys masked; table/schema caches with TTL/invalidation; `ConfigRestClientApi` injection or reflection option.

## Module: yarina-spark-rest-client
*Source files: Maven module `yarina-spark-rest-client`*

- **Spark REST client**: Java client utilities for interacting with Spark REST endpoints used by Yarina Spark integration components.

## Module: yarina-state-rest-client
*Source files: Maven module `yarina-state-rest-client`*

- **State service REST client**: Java client for `yarina-state-svc` API, used by scheduler/task executor/UI/integrations.

## Module: yarina-state-svc
*Source files: `./yarina-state-svc/doc/readme.md`, `./yarina-state-svc/doc/restapi.md`*

- **Dataset interval state storage**: stores LOCKED/SUCCESS intervals covering dataset time series.
- **Conflict protection**: rejects writes when `lockSource` does not match recorded unclosed interval (`LockedStateRuntimeException`).
- **Gap search**: returns intervals without SUCCESS in a requested window; returns whole requested interval when no states exist.
- **Compact state write**: overlapping intervals compressed/split on write; duplicates excluded by unique constraint.
- **REST API, security, audit**: `/wrong`, PUT/GET dataset state endpoints, `StateRestClientApi`, Keycloak OAuth2/JWT, `client_credentials`, audit logging.

## Module: yarina-task-executor-api
*Source files: Maven module `yarina-task-executor-api`*

- **Task execution contracts**: `TaskProcessor` interface, task body abstractions, data source abstractions, SQLTemplate resolver and shared contracts used by executor service and Spark apps.

## Module: yarina-task-executor-rest-client
*Source files: Maven module `yarina-task-executor-rest-client`*

- **Task executor REST client**: Java client for task-executor management/control endpoints.

## Module: yarina-task-executor-spark-api
*Source files: `./yarina-task-executor-spark-api/doc/readme.md`*

- **Spark task execution contracts**: API/contracts for Spark-side task bodies and execution integration, separating distributed task logic from specific processor implementations.

## Module: yarina-task-executor-spark-dataset-app
*Source files: `./yarina-task-executor-spark-dataset-app/doc/kafka-processor-bodies.md`*

- **Spark dataset application**: executes ProcessBody logic on Spark cluster side; BodyStarter selects/configures required ProcessBody.
- **Kafka catalog read/write**: accesses Kafka topics through `yarina-spark-kafka-catalog` (`spark.sql.catalog.<DataSourceDTO.keyName>`); secrets resolved by catalog through `SecretProvider`.
- **Kafka/streaming processor bodies**: `TimeBasedKafkaSparkTaskProcessorBody` (one bounded broker-time interval `[start,end)`, no checkpoint, idempotent MERGE by PRIMARY/UNIQUE); `ContinuousKafkaSparkTaskProcessorBody` (checkpointed StreamingQuery over one/many Kafka sources, foreachBatch split by topic, `maxIterations`, `maxOffsetsPerTrigger`/`maxBytesPerTrigger`, commit only after successful MERGE); `KafkaSparkProcessorBodyAbstract` (shared source discovery, catalog wiring, global temp views, MERGE rendering).

## Module: yarina-task-executor-spark-dq-app
*Source files: `./yarina-task-executor-spark-dq-app/doc/README.md`*

- **Spark DQ application**: runs Data Quality checks as a Spark submission (not a long-running service); evaluates quality metrics for one dataset increment, publishes results to Kafka and exits.
- **Runtime contract**: `SparkProcessorApplicationDQ`, `sparkTaskProcessorDQBody`, `SparkTaskProcessorDQBody`/`QualityMetricRunner`; loads enabled `QualityMetricsConf` for target dataset and runs them independently.
- **DQ configuration layers**: dataset columns/constraints (including `constraintLevelCheck: dataQuality`) and `QualityMetricsConf` (test sets, metric, thresholds, expectations, severity).

## Module: yarina-task-executor-svc
*Source files: `./yarina-task-executor-svc/doc/readme.md`, `./yarina-task-executor-svc/doc/processors.md`, `./yarina-task-executor-svc/doc/properties.md`, `./yarina-task-executor-svc/doc/scaling.md`*

- **Task intake and execution**: consumes Kafka `scheduled_task_msg`; filters by `taskExecutionServiceGroupName` and consumer `group.id`.
- **Locking, liveness, parallelism**: locks task in scheduler-svc, gets merged config, sends heartbeat, returns SUCCESS/FAILED/CONF_ERROR; concurrency limited by consumer/thread pool.
- **TaskProcessors**: Spark (`sparkStandAloneClusterTaskProcessor`, REST `/v1/submissions`, sparkConf priority, polling/final status, driver-loss abort), State-model (`LockedStateTaskProcessor`, `SuccessStateTaskProcessor`, `DependencyCheckStateTaskProcessor`), JDBC (`JdbcTaskProcessor`, sqlTemplate dialect, runtime secret resolution).
- **Task bodies and scaling**: template SQL bodies (`AppendSQLProcessorBody`, `MergeSQLProcessorBody`, `CreateTableSQLProcessorBody`, `CompactTableSQLProcessorBody`) and Spark-only DQ body; vertical/horizontal/segmented scaling.
- **Domain source settings and secrets**: per-domain/per-datasource `service-properties` override config-svc values on execution path; Spark tasks use URLs without credentials, protected `YarinaSecureJDBCTableCatalog`, Driver/Executor password resolution, security option stripping.

## Module: yarina-task-proxy-for-spark
*Source files: `./yarina-task-proxy-for-spark/doc/readme.md`*

- **REST proxy for Spark Submit**: accepts Spark Standalone REST API format (`/v1/submissions/create`).
- **PostgreSQL queue and concurrency**: dispatch with `FOR UPDATE SKIP LOCKED`; single-row kill lock with `FOR UPDATE NOWAIT`; lock contention returns HTTP 200 `success=false`.
- **Cluster adapters**: Standalone, Kubernetes, YARN, MESOS (stub); adapter selected at startup; adapter contract `createSubmission`, `killSubmission`, `getSubmissionStatus`, `clearCompleted`, default `postClear`.
- **Schedulers**: SubmissionScheduler (Virtual Threads spark-submit dispatch), ClusterStatusScheduler (cluster status sync), CleanupScheduler (delegates to `SparkProxyService.clear()`).
- **Task management and status model**: create/status (DB-stored status), kill (no row deletion, final/WAITING aware), killall (non-final statuses), clear (terminal records older than retention, `<domain>:CONTROL`); statuses WAITING/SUBMITTED/RUNNING/FINISHED/FAILED/KILLED/ERROR/UNKNOWN with corrected K8s/YARN/Standalone mappings.
- **Observability and security**: Prometheus metrics, Actuator, OAuth2/OIDC Keycloak, audit logging, `GlobalExceptionHandler` error responses.

## Module: yarina-task-proxy-for-spark-api
*Source files: Maven module `yarina-task-proxy-for-spark-api`*

- **Spark proxy API/contracts**: shared DTOs and contracts for Spark proxy service and its clients (submission request/response/status models, including `ExternalStatus`).

## Module: yarina-task-proxy-for-spark-rest-client
*Source files: Maven module `yarina-task-proxy-for-spark-rest-client`*

- **Spark proxy REST client**: Java client for `yarina-task-proxy-for-spark` endpoints used by UI and integrations.

## Module: yarina-ui-svc
*Source files: `./yarina-ui-svc/doc/readme.md`, `./yarina-ui-svc/doc/arch/architecture.md`*

- **Unified web console (BFF)**: thin stateless service aggregating data from all services; React/Vite SPA in service static resources.
- **Monitoring surfaces**: Services graph/status probes, Catalog (sources/schemas/datasets, model/DDL, lineage, constraints), Schedules (instances and DAG), SparkJobs (proxy create/status/kill/killall/clear), dataset interval states, VCS log/object log panels.
- **Modelling workbench**: workspace from central Git repo branches, create/edit configuration documents (schema form/raw YAML/visual editors), branch creation, review submit, deep link `?section=modeller&workspace=<id>`.
- **Workspace/Git integration**: `WorkspaceStorage` SPI (Local FS/S3), `WorkspaceManager/Seeder`, cleanup TTL; `VcsClient`/`GitVcsClient` (JGit), per-domain credentials, per-domain branch panel, workspace as `(domain, branch)` pairs, per-domain review, arbitrary repo layout support, `DomainLayout` scoping.
- **Editors and automation**: schema-driven form editor, raw YAML/CodeEditor, visual editors (ERDiagram, DataLineageDiagram, DAG) on React Flow; lineage automation endpoints/actions (sources/receivers transitive closure, layered layout).
- **Security/RBAC/audit**: Keycloak OAuth2 authorization code flow, CSRF protection, domain-driven RBAC (`VIEWER`/`EDITOR`/`CONTROL`, `WORKSPACE_ADMIN`), workspace ownership, admin surface; user-initiated BFF actions audited under real username.

## Module: yarina-validators
*Source files: Maven module `yarina-validators`*

- **Validation utilities**: shared validation components/rules used by Yarina modules for configuration and data validation.