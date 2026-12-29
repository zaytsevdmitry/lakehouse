# Changelog

## [12э\2]


### Added

#### Data lineage UI and BFF (`yarina-ui-svc`)
- Catalog and Modeller data-lineage views now share `DataLineageCanvas`: depth selector (`1`/`2`/`3`/`All`), three auto-layout modes (`Default`, `Aligned (Left-to-Right)`, `Reverse (Right-to-Left)`), `Fit view`, full-screen expand, always-visible upper-left info panel (datasets count or full table name/key with Copy and `In/Out/Chain` metrics), chain highlighting, and root/leaf node colors.
- Catalog `Lineage` preloads dataset metadata for graph vertices with a component-level cache and in-flight dedup so full table names and selection metrics are shown immediately; lineage BFF endpoints accept `upstreamDepth`/`downstreamDepth` (catalog) and `depth` (workspace sources/receivers, level-tracked cycle-safe traversal with `canView` checks).
- Updated `yarina-ui-svc` EN/RU READMEs and frontend architecture docs; frontend tests extended for the lineage canvas, catalog tabs and section.
- Fixed yarina-scheduler-svc task producer extended options
### Changed

- **Catalog UI (`yarina-ui-svc`)**: the tree filter is pinned above a scrollable tree container so it stays visible while browsing long catalogs.

## [1.2.1] — 2026-12-20

### Added

#### Task executor concurrency and Kafka rebalance handling (`yarina-task-executor-svc`)
- Long-running tasks no longer block the Kafka consumer: the listener executes tasks in a bounded `ThreadPoolExecutor` (`yarina.task-executor.scheduled.task.max-concurrent-tasks`, default `1`) while the consumer keeps polling with `max.poll.records=1` and manual acknowledgements.
- Added a Kafka error handler based on `ContainerPausingBackOffHandler` / `ListenerContainerPauseService` (5-second fixed backoff, unlimited attempts). Retries are now performed by Kafka redelivery instead of a blocking sleep/retry loop inside the listener, which previously led to consumer rebalances during long-running tasks.
- A task rejected because the pool is full is released back to the scheduler with status `QUEUED` and its message is not acknowledged, so it is redelivered; messages for other executor groups are acknowledged and skipped.
- Heartbeat is started/stopped by the worker around each task execution, and the task pool is shut down gracefully on application shutdown (`@PreDestroy`).

#### Utilities
- `.utils/kafka/topic-get-groups.bash` — helper that lists consumer groups of a Kafka `broker` container.

### Changed

- **REST client**: `RestClientHelper` retries failed calls up to 5 times with a linearly increasing delay (1s, 2s, ...). Server errors (5xx) and `ResourceAccessException` (connectivity failures) are retried; 4xx responses are not.
- **Executor / scheduler responsibilities**: `ExecuteService.takeAndRunTask` now only executes a task and returns `TaskResultDTO`; lock release and heartbeat handling moved to `ScheduledTaskKafkaConsumerService`. `HeardBeatService` uses its own single-threaded scheduled executor and a `ConcurrentHashMap` instead of Spring `@Scheduled`, with per-task error isolation.
- **Requeue support**: scheduler `releaseTask` accepts `Status.Task.QUEUED` and resets `beginDateTime` / `endDateTime` / `serviceId` when a task is returned to the queue.
- **Configuration**: `yarina.task-executor.scheduled.task.max-concurrent-tasks` replaces `...kafka.consumer.concurrency` (listener concurrency is fixed at `1`). Scaling/properties documentation and the compose command line were updated accordingly.
- **Release versioning**: `YARINA_VERSION` in the repository-root `.env` (`1.2.1`) is now the single source of truth; `demo/k8s/.env` was removed and `pom.xml` revision bumped to `1.2.1`.
  - k8s scripts (`bootstrap-configs.bash`, `install.bash`, `remove_images.bash`, `uninstall.bash`) source `../../.env`; `install.bash` uses `helm upgrade --install ... --set global.yarinaVersion="${YARINA_VERSION}"`, and image names for loading/removal are derived from the variable.
  - Helm charts no longer hardcode `appVersion` or a default `global.yarinaVersion`; templates require `global.yarinaVersion` and use it for image tags, jar names and version labels.
  - Docker build scripts source the root `.env`, and `LH_VERSION` was removed everywhere. The `yarina-spark-aws` build passes `YARINA_VERSION` as a build arg; its Dockerfile uses it in `ADD` / `LABEL`.
  - Compose demo: all 21 Yarina image tags and jar versions are interpolated from `YARINA_VERSION` with a fail-fast `${YARINA_VERSION:?...}` check; `demo/compose/.env` is a symlink to `../../.env` and the install README documents the new flow.

### Removed

- `TaskLockNotFoundException` and `TaskLockTryExcessedException` — the retry/lock lookup logic that used them was removed from the consumer.
- Obsolete `datasource.puml` diagram in `yarina-common`.

## [1.2.0]  2026-12-01

### Added

#### Kafka catalog for Spark (`yarina-spark-kafka-catalog`)
- New Spark DataSource V2 module that exposes Kafka topics as regular Spark tables. Table metadata is loaded from Yarina `DataSetDTO` / `DataSourceDTO` (`keyName` is the catalog table name, `tableName` is the physical Kafka topic).
- Read support: batch and micro-batch streaming reads via the Kafka client API; offset options `startingOffsets`/`endingOffsets` (`earliest`, `latest`, or JSON per-partition map) and `maxOffsetsPerTrigger`.
- Batch broker-time index: `startingTimestamp`/`endingTimestamp` (ISO-8601 with offset or epoch ms) resolve `[start, end)` per partition through `KafkaConsumer.offsetsForTimes`, so only the selected segment is shipped to Spark. Timestamp bounds are batch-only.
- Write support: V2 append/streaming write with JSON value serialization, optional `key.column`, producer options and `ACCEPT_ANY_SCHEMA` for subset writes.
- Synthetic read-only broker columns appended to every table: `timestamp`, `offset`, `valueSize`; excluded from JSON writes and protected from payload/key-column name collisions.
- Metadata/config resolution: `KafkaTableCatalog`, schema resolution with cache invalidation, table cache TTL (`table.cache.ttl.ms`), `ConfigRestClientApi` injection/reflection, Kafka option normalization, and secret resolution through Yarina `SecretProvider` (JAAS placeholder resolved only at client creation; provider keys masked in logs).
- Tests: unit tests for offsets/options/schema/serialization/timestamp/table catalog and a Testcontainers Kafka integration test.

#### Kafka / streaming processor bodies (`yarina-task-executor-spark-dataset-app`)
- `ContinuousKafkaSparkTaskProcessorBody` (`continuousKafkaSparkTaskProcessorBody`): long-running streaming ingestion from one or more Kafka source datasets into a target table via the configured `getMergeDML()`. One StreamingQuery/checkpoint covers all Kafka sources; batches are split by source into global temp views; `maxIterations` counts successful MERGEs; checkpoint commits only after a successful MERGE; `maxOffsetsPerTrigger` and/or `maxBytesPerTrigger` supported.
- `TimeBasedKafkaSparkTaskProcessorBody` (`timeBasedKafkaSparkTaskProcessorBody`): one bounded batch read for `[intervalStartDateTime, intervalEndDateTime)` supplied by the scheduler, using broker-side `startingTimestamp`/`endingTimestamp` with a Spark-side safeguard filter; no checkpoint/offset commit; replay is idempotent through the target PRIMARY/UNIQUE MERGE key.
- `KafkaSparkProcessorBodyAbstract`: shared source discovery (`dataSetKeyName` target → `sources` → Kafka `DataSourceDTO`), catalog-name derivation from `DataSourceDTO.keyName`, `ConfigRestClientApi` injection into `KafkaCatalogConfig`, global temp-view wiring and MERGE rendering.
- Documentation: `yarina-task-executor-spark-dataset-app/doc/kafka-processor-bodies.md` and `doc-ru/kafka-processor-bodies.md`.

#### Demo / configuration
- Demo Kafka data source, datasets, tasks, schedule and scenario for Kafka/DQ streaming flows (`demo/conf_git/domains/platform/...`), including `continuousKafkaSparkTaskTemplate` and `dq_metrics_from_kafka`.

### Changed

#### Spark proxy service (`yarina-task-proxy-for-spark`)
- `kill(id)` no longer deletes rows. `WAITING` submissions become `KILLED` with message `Killed while waiting in queue`; final statuses are no-op responses; non-final submissions with an external `submissionId` call `adapter.killSubmission`, set `KILLED` on success, mark rollback-only on adapter failure, and propagate adapter exceptions as HTTP 500.
- `kill(id)` now locks a single row with `SELECT ... FOR UPDATE NOWAIT` (`findByIdLockNoWait`). Lock contention is translated from `CannotAcquireLockException` to HTTP 200 with `success=false` and message `Submission is already being processed by another process`.
- `killAll()` selects IDs from `ExternalStatus.NOT_FINAL_STATUSES` (`WAITING`, `SUBMITTED`, `RUNNING`, `UNKNOWN`) through `findIdsByStatusIn` and calls `kill(id)` per row; the response reports the selected count.
- Cleanup is delegated to `SparkProxyService.clear()`, shared by `CleanupScheduler` and `POST /clear`. `clear()` claims terminal rows with `claimForCleanup(batchSize, retentionSeconds, ExternalStatus.FINAL_STATUS_NAMES)`, calls `adapter.clearCompleted(submissionId)`, and deletes only successfully cleared rows. `POST /clear` requires `<domain>:CONTROL`.
- `SparkAdapter` contract changed: `killAllSubmissions()` removed, `clearCompleted(String submissionId)` added, `postClear()` kept as a default no-op hook. Kubernetes `clearCompleted` delegates to `killSubmission`, and missing Kubernetes driver pods are treated as a successful kill.
- Status model corrections: Kubernetes `Pending` maps to `SUBMITTED`; YARN `NEW/NEW_SAVING/SUBMITTED/ACCEPTED` map to `SUBMITTED`; `ExternalStatus.fromInternal()` is an identity mapping with `UNKNOWN` fallback; final/non-final status sets are exposed by `ExternalStatus`.
- Repository bulk updates/deletes use `@Modifying(clearAutomatically = true, flushAutomatically = true)`; repository API adds `findByIdLockNoWait`, `findIdsByStatusIn`, and status-aware `claimForCleanup`.
- `GlobalExceptionHandler` generic error message changed to English: `Internal error: <message>`.

#### Documentation
- Spark proxy EN/RU READMEs updated for kill/clear semantics, lock contention, error responses, status mappings, adapter contract, cleanup delegation, and concurrency/persistence-context notes.
- Spark proxy PlantUML diagrams updated: `activity-killSubmission`, `activity-killAllSubmissions`, `activity-clearCompleted`, `sequence-cleanup`, and kill/killall/clear sections of `sequence-diagrams`.

### Fixed

- Spark proxy Kubernetes adapter fixes and demo/K8s deployment fixes (`#29` follow-up work, 1.1.2 fix line).
- Data quality mechanics fixes: DQ SQL templates/metrics/configuration adjustments and demo quality scripts.

### Compatibility

- `POST /kill/{submissionId}` no longer deletes `spark_submissions` rows; cancelled rows remain until cleanup retention expires. Clients that assumed deletion after kill should rely on submission status instead.
- `SparkAdapter` implementors must replace `killAllSubmissions()`/parameterless clear handling with `clearCompleted(String submissionId)`; bulk kill is handled by `SparkProxyService`.
- Kafka catalog module requires Spark 3.5.x (Scala 2.12), Java 17, a Kafka broker, and a Yarina `ConfigRestClientApi` implementation in the driver JVM.

## [1.1.1] — 2026-11-11

Incident fix: Spark credential providers hammered OpenBao with redundant requests. With
`fs.s3a.impl.disable.cache=true` every `FileSystem.get` created a fresh `S3AFileSystem`,
a fresh `BaoS3CredentialsProvider`, a fresh per-instance `SecretCache` and a fresh
`VaultHttp` client (with its own Kubernetes login) — and every cache miss fetched the
S3 key pair with **two** HTTP reads instead of one. The load on OpenBao scaled with the
number of filesystem instances instead of the TTL. All caches and clients are now
**JVM-wide**, so the OpenBao load is proportional to the TTL window again.

### Changed

#### JVM-wide caching in `BaoS3CredentialsProvider`

- The credential cache and the Vault clients moved to `static` fields shared by **all**
  provider instances in the JVM: two instances with the same `(vaultUrl, secretPath)`
  perform a single Vault read; 100 `FileSystem.get` calls with
  `fs.s3a.impl.disable.cache=true` cause at most two Vault reads and one login
  (integration-tested).
- Composite cache key `bao:s3:<vaultUrl>:<secretPath>` — different buckets (different
  secret paths) and different Vault servers never share an entry.
- Composite client key `<vaultUrl>|<vaultRole>|<k8sAuthPath>` — different auth roles
  get different clients.
- `refresh()` now invalidates only the caller's own `(vaultUrl, secretPath)` entry
  instead of clearing the whole cache, so neighbouring buckets stay cached.
- `vault-url` / `secret-path` are validated in the constructor (fail-fast) with the
  same error messages.

#### Batch reads and a shared HTTP client in `VaultHttp`

- New `getSecretPayload(secretPath)` returns the whole KV v2 payload in **one** HTTP
  request — an access/secret key pair is fetched with a single call instead of two.
- A single JVM-wide `HttpClient` backs every `VaultHttp` instance and the Kubernetes
  login (connections are reused instead of multiplied).
- New constructor overload `VaultHttp(vaultUrl, options, explicitToken)` for
  multi-cloud setups; explicit tokens are used as-is and are never refreshed.
- 403 with a Kubernetes-auth token triggers a single-flight re-authentication
  (one login) and exactly one retry; static `VAULT_TOKEN`/explicit tokens still fail
  fast on 403.

#### Single-flight loading and TTL eviction in `SecretCache`

- `computeIfAbsent(key, loader)` guarantees one concurrent load per key: 50
  simultaneous misses cause one HTTP request, the rest wait for its result. The
  `ConcurrentHashMap` bucket lock is never held for the duration of the loader.
- Expired entries are now removed from the cache on access instead of lingering in
  memory.
- Errors are still never cached.

### Added

- New option `fs.s3a.bao.vault-k8s-token-path` (S3A) / `vault-k8s-token-path` (client
  options) for the Kubernetes ServiceAccount JWT location.
- **Metrics** (`org.yarina.security.SecurityMetrics`, dependency-free, exported via JMX
  MBean `org.yarina.security:type=SecurityMetrics` and `scrapePrometheus()`):
  `cache_hits_total`, `cache_misses_total`, `cache_evictions_total`,
  `vault_requests_total{op}`, `provider_instances_created_total`,
  `vault_http_requests_total{status}`, `vault_auth_total`, `vault_token_refresh_total`.
  The `Counters` MBean attribute is now a JMX open type (`TabularData`, one row per
  counter) so the Prometheus JMX exporter javaagent can scrape it; the counters arrive
  as `yarina_security_counters_total{metric="<metric id>"}` (verified with
  jmx_prometheus_javaagent 1.7.0).
- **Tests** (both modules, JDK-only stubs of OpenBao and S3): `cacheIsSharedAcrossProviderInstances`,
  `differentSecretPathsDoNotShareCacheEntry`, `differentVaultUrlsUseDifferentClients`,
  `refreshInvalidatesOnlyOwnKey`, `concurrentMissDoesNotCauseThunderingHerd`,
  `vaultRoleIsPassedToHttpClient`, `vaultUrlComesFromHadoopConfNotEnv`,
  `batchFetchMakesSingleHttpCall`, `s3aFileSystemReuseDoesNotMultiplyVaultCalls`
  (integration with real `S3AFileSystem`), `tokenRefreshOn403`, `failedFetchIsNotCached`.
- README (en/ru): cache scope, secret rotation, TLS/transport security, multi-bucket and
  multi-cloud configuration, authentication priorities, metrics and diagnostics,
  payload examples, troubleshooting for login storms and 403 tokens, a new section
  "Setting up metrics export to Prometheus" (JMX exporter javaagent on
  driver/executors, Prometheus scrape jobs, PromQL examples); the proxy README gained
  a "Prometheus setup" section.
- **Demo stand**: Prometheus (`prom/prometheus:v3.16.0`, UI on host port 19090 — 9090
  is taken by Trino) and Grafana (`grafana/grafana:13.3.1`, host port 13000,
  admin/admin, pre-provisioned Prometheus datasource) in `demo/compose`; scrape
  configuration `demo/compose/conf_infra/prometheus/prometheus.yml` (proxy job plus
  the Spark SecurityMetrics jobs: the JMX exporter javaagent is baked into the
  `yarina-spark-aws` image and wired in via `demo/compose/conf_infra/spark-defaults.conf`
  and `demo/compose/conf_infra/security-metrics.yaml`).

### Compatibility

- The JDBC path (`YarinaSecurityContext`, `BaoJdbcSecretProvider`, `SecretResolver`) is
  unchanged; configurations without `secretProvider` behave exactly as before.
- Timeouts (3 s connect / 5 s read), log redaction (`[redacted]` paths) and the
  no-retry-on-non-200 policy are preserved.

## [1.1.0] — 2026-11-03

The project is renamed from **Jarina** to **Yarina**, the modeller gets **lineage automation**
for its diagram editors, and the ecosystem gains an **Apache Airflow integration**. Workspace
creation and repository handling were hardened for repositories whose layout is arbitrary
(flat repositories, business folders called `domains/`, multi-domain containers).

### Changed

#### Project rename: `Jarina` → `Yarina`

- **All module directories, Maven artifacts and Java packages** are renamed: `jarina-*` →
  `yarina-*`, `org.jarina.*` → `org.yarina.*`. This is a **breaking** change for every
  external build, import, script or dependency that refers to the old coordinates.
- **Deployment identifiers** follow: Docker images, Helm charts and values
  (`demo/k8s/yarina-management-helm-charts`), the Keycloak realm (`yarina-realm.json`), the
  Trino catalog (`yarina.properties`), the demo data source (`yarinastorage`) and the CI
  workflows.
- **Configuration prefixes** move from `JARINA_*` to `YARINA_*` and from `-Djarina.*` to
  `-Dyarina.*` (including `yarina.domains.*` system properties in `demo/compose`). Deployments
  that still export `JARINA_*` variables or pass `-Djarina.*` properties must migrate.
- `README`, `README_ru`, the `doc/`/`doc-ru/` trees, `SUMMARY_FEATURES.md` and the demo
  scenarios are updated to the new name; the product is "Yarina dataset self service".

### Added

#### Lineage automation in the modeller (`yarina-ui-svc`)

- **Workspace lineage endpoints**:
  - `GET /api/workspaces/{workspaceId}/lineage/sources?keyName=<dataSet>` — all transitive
    upstream data sets of a data set;
  - `GET /api/workspaces/{workspaceId}/lineage/receivers?keyName=<dataSet>` — all transitive
    downstream data sets.
  The graph is built from the `DataSet` documents of the workspace (the `sources` map/list is
  accepted in both forms), is cycle-safe, and is filtered per vertex by the viewer-level role
  of the owning domain.
- **`DataLineageDiagramEditor`** gained **Add sources** and **Add receivers** actions: the
  editor queries the new endpoints, adds the missing nodes and distributes them on the left
  (sources) or right (receivers) of the selected data set instead of requiring every node to
  be added manually.
- **Catalog diagrams** (`LineageTab`, `RelationsTab`) were rewritten to a layered layout:
  everything that feeds the selected data set is placed in columns on the left, everything it
  feeds in columns on the right, and the nodes can be dragged without the layout being
  recomputed on every render.

#### Apache Airflow integration (`yarina-airflow-integration`)

- New standalone module with **separate `2.x/` and `3.x/` plugin trees** (the code is duplicated
  on purpose, so a user copies exactly one folder into `$AIRFLOW_HOME/plugins`). Only
  `apache-airflow-providers-http` is required.
- **Hooks**: `YarinaBaseHook` (OAuth2 `client_credentials`, JSON headers, timeouts, sanitised
  connection extras, unified error handling), `YarinaStateHook` (`put_state`, `get_states`,
  `post_wrong`, lock-source resolution), `YarinaConfigHook` (dataset and resolved sources) and
  `YarinaSparkProxyHook` (`create_submission`, `get_status`).
- **Operators**: `YarinaStateCheckOperator` (1:1 with the task-executor's
  `DependencyCheckStateTaskProcessor`), `YarinaStateLockOperator` / `YarinaStateUnlockOperator`
  (including emergency `force_unlock`) and `YarinaSparkSubmitOperator` (builds the submission,
  pushes `spark_submission_id` to XCom and polls until `FINISHED`, failing on
  `FAILED`/`KILLED`/timeout).
- **Two reference workflows**: interval-state lifecycle
  (`check dependencies → LOCK → ETL → SUCCESS/unlock`) and Spark submission through
  `yarina-task-proxy-for-spark`.
- **Configuration, security and examples documentation** in `doc/` and `doc-ru/`, DAG templates
  for both Airflow majors, a CI workflow and an Airflow service in the demo compose stack.

### Fixed

#### Flat repositories vs multi-domain containers (`yarina-domain-api`)

- `DomainLayout` now recognizes a multi-domain repository **positively** instead of treating
  every file under `domains/` as a container:
  - the selected domain's own `domains/<domain>/` subtree must exist, **or**
  - every YAML file must live under `domains/<name>/` and **all** first-level names must be
    configured domains.
  A flat, per-domain repository that merely keeps its business folders under a folder called
  `domains/` (e.g. `domains/aaaa/datasets/...`) is kept whole; previously such a repository
  could be scoped to a non-existent subtree and the workspace appeared empty.
- `DomainSettings.allDomainNames()` exposes all configured domains (including nested ones) for
  that detection; `DomainVcsFactory.repositoryFor(spec, knownDomains)` and `GitVcsClient` pass
  the names through to the review side, so the commit path uses the same layout rule as the
  snapshot path. Without the names a brand-new domain (no subtree yet) cannot be recognized.
- Workspace export is now diagnosable: creation logs the selected `(domain, branch)` pairs, the
  raw and post-scoping file counts with the `domainLayout` decision, the per-selection export
  counts and a read-back verification; a warning is emitted when scoping removes every file, a
  failed selection aborts creation and the partially seeded workspace is deleted. Local FS and
  S3 storage also log export/delete operations and S3 request failures.
- `GitOpsChangeSetBuilder` logs every file it processes in `yarina-config-svc`.

#### Arbitrary repository layout in the modeller (`yarina-ui-svc`)

- `EditorService` no longer requires `.yaml` files or a directory derived from the document
  `kind`:
  - metadata documents are recognized by their `kind` field, wherever they live; a YAML file
    that fails to parse is still listed as an unknown file instead of breaking the tree;
  - non-YAML text files (SQL, JSON, Markdown, ...) are listed, read and saved as plain text;
    binary/unreadable files are listed without failing the tree;
  - a new document is created in the explicitly requested `directory` (or at the root of the
    first selected domain folder when it is omitted) — never in a folder guessed from `kind`;
  - rename preserves the original extension, so `script.sql` stays a `.sql` file; `.tmp` files
    and `_workspace.json` remain non-editable.
- These rules keep workspaces usable for repositories that do not follow the conventional
  `<kind-directory>/<keyName>.yaml` layout.

#### Task execution and Spark submissions

- `SQLProcessorBodyAbstract` injects the configuration **global variables**
  (`yarina.config.gvars.*`) into the Jinjava context before the source configuration and the
  scheduled task, so SQL templates can reference them with `{{ <name> }}`. The later contexts
  still override a variable on a name clash.
- `SparkSubmissionRepository.updateStatus` / `completeTask` now set `updated_at = now()`, so the
  timestamp tracks the last status transition and the retrieval-based cleanup
  (`claimForCleanup`, which filters by `updated_at`) sees the real age of a finished submission.

## [1.0.0] — 2026-10-21

Configuration domains were **extracted into a dedicated functionality** and Git support was
**simplified** to a single implementation shared by `yarina-config-svc` and `yarina-ui-svc`.
All domain parsing, canonicalization, ordering and validation now live in one place — the
`yarina-domain-api` module — while the services only transport the raw properties.

### Added

#### Domains as a standalone functionality in `yarina-domain-api`

- **Shared domain model** (`org.yarina.domain.settings`): `DomainSettings`
  (`@ConfigurationProperties`, namespace `yarina.domains.<name>`), `GitProperties` and
  `GitCredentialsSettings`. `DomainSettings` owns the whole domain tree: `rootDomains()`,
  `nestedDomains(parent)`, `orderedDomains()` (depth-first, parents before children,
  `priority` ascending, absent priority last, ties by name), `domainSettings(name)` (searches
  the whole tree, so nested domains resolve by their leaf name), `hasRepository`, `branch` and
  `buildSpec(domain, requireClonePath)` → `DomainVcsSpec`. `afterPropertiesSet()` canonicalizes
  the domain keys and fails fast on case-insensitive collisions.
- **New domain parameters**: the domain tree moved to the neutral `yarina.domains.<name>.*`
  namespace, shared by every service:
  - `yarina.domains.<name>.priority` — apply order within one level (ascending, absent = last);
  - `yarina.domains.<name>.git.repository-url` — repository of the domain (a domain is active
    iff this is set);
  - `yarina.domains.<name>.git.branch` — tracked branch (default `main`);
  - `yarina.domains.<name>.git.local-clone-path` — local clone owned by the service;
  - `yarina.domains.<name>.git.credentials.auth-type` — `ssh` | `token` | `basic` (inferred:
    `ssh` when a private key path is set, `token` when any credential is set, otherwise
    anonymous access);
  - `yarina.domains.<name>.git.credentials.ssh-private-key-path` / `.username` / `.token` /
    `.password` — **per-domain credentials, no global account and no merge**;
  - `yarina.domains.<name>.domains` — nested sub-domains.
- **Scheduler cadence split out of the domain model**: the VCS sync cycle in
  `yarina-config-svc` is parameterized by the Spring scheduler, not by a domain, and moved from
  `yarina.config.vcs.git.sync.*` to `yarina.config.vcs.sync.{enabled, interval-ms,
  initial-delay-ms}`.
- **Canonical documentation**: new `yarina-domain-api/doc/readme.md` (+ `doc-ru/readme.md`)
  describing the shared domain model; the `yarina-config-svc` and `yarina-ui-svc` documents now
  summarize the service-specific concerns and link to it.

### Changed

#### Simplified Git support

- **Single Git integration**: the transport-agnostic `VcsClient` SPI with one JGit
  implementation (`GitVcsClient`) is the only VCS path; the previous `VcsProvider` abstraction
  and the alternative API clients were removed, and `VcsException` is the single exception type.
- **Host-key handling made headless-safe**: SSH transport now accepts every host key without any
  interactive prompt (trust on first use, still persisted into `known_hosts` via
  `OpenSshServerKeyDatabase`). Headless services no longer fail with
  `TransportException: Server key did not validate` or block on the
  `Accept and store this key?` prompt. The SSH session factory is now built with an explicit
  `~/.ssh` directory and a `JGitKeyCache` (previously a `null` directory crashed the factory).

#### Service changes

- **`yarina-config-svc`**: `YarinaVCSProperties` is reduced to the sync settings;
  `GitVcsClientFactory.create(domainName)` and `GitOpsScheduler` resolve domains through the
  shared `DomainSettings`; `@EnableConfigurationProperties(DomainSettings.class)` registers the
  bean.
- **`yarina-ui-svc`**: `ModellerProperties` keeps only storage/auth/session/logging; the
  modeller resolves repositories through `DomainSettings` (`ModellerVcsCatalog`), and all
  consumers (`VcsService`, `ReviewService`, `CatalogService`, `ScheduleService`,
  `VcsLogService`, `ModellerConfiguration`) use it.
- **Compose demo**: `demo/compose/docker-compose.yaml` migrated to `yarina.domains.*` and
  `yarina.config.vcs.sync.*`; the removed `system-account` / provider / legacy arguments dropped.
- **Active catch logging**: every `catch` block in the VCS paths of `yarina-config-svc` and
  `yarina-domain-api` now logs the error message **and** the full stack trace through SLF4J.
- **Tests**: `GitOpsSchedulerUnitTest`, `GitVcsClientFactoryTest` and
  `YarinaVCSPropertiesCredentialsTest` retargeted to `DomainSettings`; ui-svc tests
  (`ModellerVcsCatalogTest`, `CatalogServiceTest`, `ScheduleServiceTest`, `ReviewServiceTest`,
  `RbacEnforcementTest`, `ModellerPropertiesBindingTest`) updated; the legacy
  `YarinaVCSPropertiesLegacyTest` removed. Backend totals remain 20 / 101 / 107 for
  `yarina-domain-api` / `yarina-config-svc` / `yarina-ui-svc`.

### Removed

- **Global `system-account` credentials** (`yarina.config.vcs.system-account` and
  `yarina.modeller.vcs-system-account`): credentials are declared per domain under
  `yarina.domains.<name>.git.credentials.*`; an empty credential block means anonymous access.
- **Legacy single-repository fallback**: the pre-domains `yarina.config.vcs.git.repository-url`
  / `yarina.modeller.domains.*` / `yarina.modeller.git.remote-url` single-repository mode (and
  the synthetic `default` domain) is gone — a domain exists only when declared with
  `yarina.domains.<name>.git.repository-url`.
- The `provider` selection property (`yarina.config.vcs.provider`,
  `YARINA_VCS_PROVIDER`) and the obsolete `git.sync.*` / `domains.*` config-svc aliases.

## [0.12.0] — 2026-10-13

Modelling access control moved from **global Keycloak roles to domain-driven RBAC**. Roles now
carry a domain prefix — `<domain>:<ROLE>` with `ROLE` in `VIEWER` / `EDITOR` / `CONTROL` — plus
a single global, non-domain `WORKSPACE_ADMIN` role.

### Changed

#### Domain-driven RBAC in `yarina-ui-svc`

- **Role model** (`org.yarina.ui.modeller.auth`): `ModellerRole` replaced by `DomainRole`
  (`VIEWER`/`EDITOR`/`CONTROL`; `VIEWER` implied by the other two, `EDITOR`/`CONTROL`
  orthogonal — `EDITOR` edits configs/repos but cannot stop tasks, `CONTROL` stops Spark tasks
  but cannot edit) and `ModellerRoleSupport` (parses `<domain>:<ROLE>`; the global
  `WORKSPACE_ADMIN` role is ignored by the domain map); `UserContext` exposes `domains` and
  `hasDomainRole`/`hasAnyDomainRole`/`hasWorkspaceAdmin`; new `DomainAccess` (allowed-domain
  resolution).
- **`GET /api/user` contract**: returns `{username, name, email, roles, domains}`; the
  `effectiveRole` string is gone. `domains` maps each domain to one display label with
  precedence `CONTROL > EDITOR > VIEWER`.
- **Server-side enforcement** stays authoritative and answers `403`: `EditorService`,
  `VcsService`, `ReviewService`, `SparkProxyController` (kill/killall → `CONTROL`),
  `AdminWorkspaceService`; `SSecurityConfig` keeps everything else `authenticated()` and gates
  the admin surface at `/api/workspace/admin/**` (`hasRole('WORKSPACE_ADMIN')`).
- **Domain filtering** of the monitoring data: `CatalogService`, `ScheduleService` and
  `VcsLogService` intersect the user's domains with the configured ones (`DomainAccess`) and
  drop rows outside them (empty result → `[]`).
- **Admin endpoints moved** from `/api/admin/**` to `/api/workspace/admin/**`
  (`AdminController`, frontend `AdminView`).
- **Frontend**: `ModellerSection` always shows the `My workspaces / Admin` tabs (a non-admin
  sees the backend `403` as a banner); `WorkspacePicker` disables **New branch** without an
  `EDITOR` role; `EditorView` derives `readOnly` per domain from `domains` (no longer from
  `effectiveRole` or `workspace.own`); the `effectiveRole`/`isAdmin`/`canEdit` helpers are gone.
- **Demo Keycloak realm** (`demo/compose/conf_infra/security/realms/yarina-realm.json` and the
  K8s configmap): realm roles are now domain roles for the configured domains
  (`platform`/`analytics`/`processing`) plus `WORKSPACE_ADMIN`; demo users `de_view` (viewer),
  `de_editor` (editor + control) and `de_admin` (workspace admin) updated accordingly. Colons in
  role names are supported by Keycloak.
- **Docs**: `yarina-ui-svc/doc/arch/architecture.md` (§9 rewritten, + `doc-ru` mirror),
  `yarina-ui-svc/doc/readme.md` (+ RU), `doc/security/security.md` (+ RU) and
  `SUMMARY_FEATURES.md` describe the domain model; the audit section states that
  user-initiated mutations are logged under the real Keycloak `username` and that writing them
  as `system` is forbidden.
- **Tests**: new `RbacEnforcementTest` (Spark kill / editor / review / admin 403s);
  `ModellerRoleSupportTest` and `SecurityContextBootTest` updated for domain roles. Frontend
  suite updated to `domains` fixtures (44 tests: `EditorView` per-domain `readOnly`,
  `WorkspacePicker` `New branch` enable/disable). Backend totals 107 tests.

## [0.11.0] — 2026-10-02

Configuration domains became first-class: **a domain is a Git repository**, and the domain stamp
(`domainKeyName`) now travels from the repository through config-svc, the scheduler, the UI
modeller and the task executor. On the UI side this arrived together with the **Modelling
workbench** — a Git-backed metadata editor with workspaces, branches and reviews.

### Added

#### Domains and per-domain repositories

- **Domain = Git repository** (`yarina-config-svc`): `YarinaVCSProperties` binds
  `yarina.config.vcs.domains.<name>` — a tree of domains, each with its own
  `git.repository-url` / `branch` / `local-clone-path` / `private-key-path`, a `priority` and
  nested `domains`. Each domain is fetched and applied on its own; the apply order is
  depth-first with parents before children (`orderedDomains()`), `priority` ascending inside one
  level, `Integer.MAX_VALUE` and last otherwise, ties broken by domain name. A domain without
  `repository-url` is skipped entirely; a failing domain skips its whole sub-tree until the
  parent succeeds. Per-domain env vars: `YARINA_CONFIG_GIT_<NAME>_URL|_BRANCH|_CLONE_PATH|_PRIVATE_KEY_PATH`.
- **Legacy single-repository mode kept**: when `domains` is empty and `git.repository-url` is
  set, that repository is exposed as one domain named `default` (`rootDomains()`); as soon as
  `domains` has an entry the legacy block is ignored and does not become an extra `default`.
  The sync cycle itself stays global: `yarina.config.vcs.git.sync.{enabled,interval-ms,initial-delay-ms}`.
- **`domainKeyName` stamping and identity rules**: `GitOpsSynchronizer.stampDomainOn(...)` stamps
  every managed kind except `Script`; `SQLTemplate` rows are content-only and shared between
  domains, their domain derived from the referencing `Driver`/`Task`
  (`SQLTemplateEntitySpecifier.domainOf()`). `keyName` stays the global primary key and is **not**
  part of a composite key with `domainKeyName`. REST-created constructs have `domainKeyName = null`.
- **Domain isolation rules**: a `Schedule` may only reference data sets of its own domain — a
  foreign or domain-less data set fails the whole commit with the new
  `DataSetDomainConflictException` (`GitOpsSynchronizer.checkScheduleDatasetDomains()`); the REST
  API refuses to overwrite a construct of one domain with a construct of another —
  `DomainConflictException` → `409 Conflict` via `rejectDomainConflict(...)` in the services of
  `DataSet`, `DataSource`, `Driver`, `Task`, `ScenarioActTemplate`, `Schedule`,
  `QualityMetricsConf` and `TaskExecutionServiceGroup`. `domain_key_name` was added to
  `vcs_sync_log` and `vcs_object_log`, and `domainKeyName` became an optional filter of
  `GET /v1_0/configs/vcs/logs` and `.../vcs/objectlogs`.
- **Domain-scoped executor configuration** (`yarina-task-executor-svc`):
  `DomainDataSourceServiceProperties` binds
  `yarina.task-executor.domains.<domainKeyName>.<dataSourceKeyName>.service-properties`
  (free-form map). `ExecuteService.prepareProperties(...)` looks it up per data source and merges
  it into `DataSourceDTO.getService().getProperties()` (`putAll` — the local value overrides the
  repository-declared one), so per-domain connection settings and secret-provider options reach
  `JdbcConnectionFactory` without being committed to Git.
- **Domain check in the scheduler** (`yarina-scheduler-svc`):
  `ScheduleTaskInstanceService.checkDomain(...)` compares the schedule domain against
  `allowedDomains ∪ {domainKeyName}` of the task's `TaskExecutionServiceGroup` (new fields
  `domainKeyName` and `allowedDomains`, the latter in the `task_execution_service_group_domains`
  collection table). A mismatch stores the `ScheduleTaskInstance` as `CONF_ERROR`, deletes the
  pending producer message and publishes nothing; a missing group is only a warning. Since
  executors are grouped solely by `taskExecutionServiceGroupName` (the Kafka `group.id`), this
  check is what keeps a foreign domain out of an executor group.
- **Per-domain repositories in the UI modeller** (`yarina-ui-svc`):
  `yarina.modeller.domains.<name>.{repository-url,branch-main}` — `GET /api/vcs/branches`
  returns one `DomainBranchesResponse {domain, branches[], branchMain}` per domain (the branch
  panel renders a domain tree), `POST /api/vcs/branch` creates a branch inside a named domain,
  and a workspace is a set of `(domain, branch)` pairs (`POST /api/vcs/workspace`) checked out
  into per-domain folders `<domain> (<branch>)` with id
  `md5(username + "|" + sorted "domain=branch")`. Review is submitted **per domain**
  (`POST /api/vcs/review/{workspaceId}`): files are grouped by their covering folder, each group
  is committed and pushed to its own domain branch and turned into an MR/PR against that
  domain's `branch-main`; an empty diff yields `NO_CHANGES`. `domainKeyName` is excluded from
  every form schema (`SchemaService.DERIVED_PROPERTIES`) — the domain comes from the repository,
  never from the file content. Resolution falls back to the legacy single repository as the
  domain `default` (`ModellerProperties.domainNames()/domainRemoteUrl()/domainBranchMain()`).
- **Tests**: `ScheduleTaskInstanceServiceDomainCheckTest` (foreign domain rejected and the task
  not published, a domain in `allowedDomains` accepted, the group's own domain accepted) and
  `DomainDataSourceServicePropertiesTest` (dynamic-map binding through `Environment`, per-entry
  isolation, same singleton exposed by `ExecuteService`).

#### Modelling workbench in `yarina-ui-svc`

- **Workspaces from a Git branch**: `WorkspaceStorage` SPI — `LocalFsWorkspaceStorage`
  (`yarina.modeller.storage.root-directory`) and `S3WorkspaceStorage` (S3 with a minimal
  built-in AWS SigV4 signer); `WorkspaceManager`, `WorkspaceSeeder`, background
  `WorkspaceCleanupTask` (inactivity TTL, default 4 h) and
  `yarina.modeller.session.inactivity-minutes`.
- **VCS provider SPI**: `LocalGitVcsProvider` (JGit), `GitLabApiVcsProvider`,
  `GitHubAppVcsProvider`, `DisabledVcsProvider` plus a factory; system technical account
  (`yarina.modeller.vcs-system-account`, auth type `ssh`/`token`/`basic`, GitHub App options);
  declarative matrix in `yarina.modeller.*` (`vcs-provider`, `auth-strategy`
  `jwt-rbac`/`token-exchange`).
- **File CRUD and editors**: `EditorController` (tree/dirs, create by `kind`+`keyName`+`directory`,
  read, save via `YamlEditorService`, rename/move/delete of files and directories, restore from
  the VCS state), schema-driven forms (`SchemaController`, `KindSchema`/`FieldSchema`,
  `EnumOptionsService`) with a form ↔ raw-YAML toggle, and React Flow visual editors —
  `ErDiagramEditor` (`kind: ERDiagram`), `DataLineageDiagramEditor`
  (`kind: DataLineageDiagram`) and a generic DAG editor. `ERDiagram`/`DataLineageDiagram` are
  non-configurational (`isConfig=false`): stored in the repository but not applied by config-svc.
- **Review, RBAC and observability**: submission to review with a comment
  (`ReviewService`), restore, modeller roles `VIEWER < EDITOR < ADMIN` with
  ownership-based edit rights and `readOnly` from `effectiveRole`, admin surface
  (`AdminController`: all workspaces, force-delete, cleanup TTL, sync-log tail), sync-log
  capacity (`yarina.modeller.logging.sync-log-capacity`).
- **New shared kinds** `ER_DIAGRAM` (order 11) and `DATA_LINEAGE_DIAGRAM` (order 13) in
  `YamlMetadataKind`, with directories `erdiagrams` / `datalineagediagrams`.
- **Frontend test suite**: Vitest 3 + React Testing Library (jsdom), configured in
  `vite.config.js` (`test/setup.js` polyfills the React Flow browser APIs) — 41 tests across
  `DataLineageDiagramEditor` (24), `FormEditor` (7), `EditorView` (5, incl. the multi-domain
  leave-on-review flow) and `WorkspacePicker` (5, incl. per-domain branch preselection).

#### Documentation and repository housekeeping

- New `yarina-config-svc/doc/content_configuration/domains.md` (+ `doc-ru` mirror): the tree
  and apply order, ownership and identity rules, isolation rules, the full property table, the
  legacy single-repository block, observability and object fields.
- New `yarina-ui-svc/doc/arch/architecture.md` (frontend architecture review with PlantUML
  sources under `doc/arch/diagrams/`) and `yarina-ui-svc/doc/doc_requirements.md`.
- Domain chapters and configuration references added to
  `yarina-ui-svc/doc/readme.md` (+ RU), `yarina-scheduler-svc/doc/readme.md` (+ RU),
  `yarina-task-executor-svc/doc/readme.md` and `properties.md` (+ RU mirrors) and
  `yarina-config-svc/doc/readme.md` (+ RU).
- `taskexecutionservicegroups.md` (EN/RU) documents `domainKeyName` and `allowedDomains`.
- **License headers**: the Apache-2.0 notice from `NOTICE` was added to every `.java`, `.bash`
  and `.sh` file that did not carry a copyright notice (via `.utils/autonotice.bash`).
- Russian VCS docs moved from `doc-ru/cvs/` to `doc-ru/vcs/`, fixing the `cvs`/`vcs` path typo;
  `content_configuration/namespaces.md` (EN/RU) removed together with the `NameSpace` kind.
- `SUMMARY_FEATURES.md` extended with a dedicated "Домены и репозитории" section and
  per-service cross-references.

### Changed

- **`ConfigurationProduceResolver` SPI replaces the `ConfigKind` enum**
  (`yarina-config-svc`): one `@Component` per kind (`Driver`, `DataSource`, `Task`,
  `TaskExecutionServiceGroup`, `DataSet`, `Schedule`, `ScenarioActTemplate`, `Script`,
  `QualityMetricsConf`) each declaring `getKind()` and `resolve(keyName)`, collected by
  `ConfigurationProduceResolverRegistry.findByKind(...)` (duplicate kinds fail fast). Kinds are
  resolved through services instead of a hard-coded DTO/order table, which is what the
  `NameSpace` kind removal and the new domain stamp needed.
- `GitVcsConfigurationProperties` replaced by `YarinaVCSProperties`; the client factory moved
  to `GitVcsClientFactory`; `GitOpsChangeSetBuilder`, `GitOpsSynchronizer`,
  `GitOpsFailureRecorder`, `GitOpsScheduler`, `VcsClient`, `GitVcsClient` and the log
  services/repositories became domain-aware.
- `CurrentDomainContext` (`org.yarina.config.vcs`) carries the domain being applied through
  the stamping and validation path.
- **`yarina-scheduler-svc`**: `ScheduleConfigConsumerService` → `ConfigurationChangeConsumerService`
  with `ConfigurationChangeKafkaConfiguration` /
  `ConfigurationChangeConsumerKafkaConfigurationProperties`, consuming the
  `configuration_changes` topic; added `TaskExecutionServiceGroupConfigService` as an in-memory
  cache of executor-group configuration (populated by Kafka change events, fetched on miss over
  REST).
- **Demo**: the configuration repository is now laid out per domain
  (`demo/conf_git/domains/{platform,processing,analytics}`), and the REST-loaded demo
  configurations moved to `demo/conf/`.
- Project and module versions bumped `0.10.0` → `0.11.0`.

### New dependencies

None. All libraries required by the Modelling workbench (`org.eclipse.jgit`,
`org.eclipse.jgit.ssh.apache`, `tools.jackson.dataformat:jackson-dataformat-yaml`,
`spring-boot-starter-oauth2-resource-server`) were already declared by the project at tag
`0.10.0` — `yarina-ui-svc` only started consuming them — so `THIRD-PARTY-NOTICES` is
unchanged.

## [0.10.0] — 2026-09-01

### Added

#### VCS — Configuration Versioning System (GitOps) in `yarina-config-svc`

Git repository as the **source of truth** for configuration metadata — the same
configuration DTOs as the REST API can be written as Kubernetes-style YAML/JSON files and
are periodically synchronized into the configuration database.

- **`VcsClient` abstraction** (`org.yarina.config.vcs`): `init` / `pull` /
  `getCurrentCommitId` / `getDiff` / `readFileContent`; supporting value types
  `VcsDiffEntry`, `VcsChangeType`, `VcsClientException` (infrastructure failures are
  retried, not marked FAILED).
- **`GitVcsClient`** (JGit): clone/open, `+refs/heads/*:refs/remotes/origin/*` fetch +
  hard reset, `DiffFormatter` with rename detection (rename reported as delete+create),
  SSH `publickey` auth via `org.eclipse.jgit.ssh.apache`.
- **`GitOpsScheduler`** — `@Scheduled` orchestrator (guarded by
  `yarina.config.vcs.git.sync.enabled=true`); `sync()` is `synchronized` and
  idempotent; skips already-applied commits, records config errors as `FAILED`, retries
  infrastructure errors.
- **`GitOpsChangeSetBuilder` + `GitOpsYamlParser` + `ConfigKind`**: only config files
  (`.yaml`/`.yml`/`.json`, no dotfiles) are considered; mandatory `kind` field;
  case-/separator-insensitive kind matching; case-insensitive enums; unknown properties
  are a hard error. 10 recognized kinds with dependency `order`.
- **`GitOpsSynchronizer`** — single-transaction atomic apply (`applyAll` in kind order,
  datasets ordered by `sources` dependencies) / `unmanageAll` in reverse order; records
  every touched construct in `vcs_object_log`; a whole commit succeeds only when the
  `SUCCESS` row is written to `vcs_sync_log`.
- **`isVcsManaged` contract** on all configuration entities: REST create/update/delete of
  a VCS-managed construct fails with HTTP `409 Conflict` (`VcsManagedException`); a
  deleted YAML file only clears the flag (two-step delete); three-way service contract
  `save(...)` / `saveVcs(...)` / `unmanage(...)`.
- **Read-only REST endpoints for the UI**: `GET /v1_0/configs/vcs/logs` (sync history
  with status/error/commitId) and `GET /v1_0/configs/vcs/objectlogs` (per-object log).
- **Configuration properties** `yarina.config.vcs.git.*`: `repository-url`, `branch`,
  `local-clone-path`, `private-key-path`, `sync.enabled` / `sync.interval-ms` /
  `sync.initial-delay-ms` (mapped to `YARINA_CONFIG_GIT_*` env vars).
- **Tests**: `GitOpsIntegrationTest`, `GitVcsClientTest`, `GitOpsChangeSetBuilderTest`,
  `GitOpsSchedulerUnitTest`, `GitOpsYamlParserTest`, `TestGitRepository` helper.

#### UI — VCSLog panel

- **`yarina-ui-svc`**: new "VCS" panel (`VCSLog` / objects search as tabs) showing the
  sync history (`SUCCESS` rows with applied commit id, `FAILED` rows with error message)
  and the per-object log; backed by `VcsLogService` / `VcsLogController`, VCS added to the
  frontend routing and API client.
- SPA assets rebuilt (`index.html`, hashed `assets/index-*`).

#### Demo — Git-sourced configs (`conf_git`) and bootstrap

- **`demo/k8s`**: configuration moved out of the `git-server` Helm chart into a dedicated
  `demo/k8s/conf_git/` tree (one config construct per YAML file, K8s-style `kind`), with
  new `bootstrap-configs.bash` to seed the `git-server` config repo that `config-svc`
  VCS syncs from.
- New/renamed task templates (`beginTemplate`, `checkTemplate`, `prepareJdbc`,
  `sparkTemplate`, `sparkDQTemplate`), a default `taskexecutionservicegroups/default.yaml`,
  and VCS wiring (repo `git://git-server:9418/config-repo.git`, branch `main`,
  `sync.enabled=true`) in `demo/k8s`/`demo/compose`.

#### Documentation

- `yarina-config-svc/doc/vcs/vcs_for_developers.md` + `doc-ru/vcs/vcs_for_developers.md`
  — VCS architecture, sync pipeline, `VcsClient` abstraction, YAML parsing, `isVcsManaged`
  contract, developer parameters, extension guide.
- `yarina-config-svc/doc/vcs/git_extension_user_guide.md` + `doc-ru/vcs/git_extension_user_guide.md`
  — repository layout, YAML format, enablement, sync semantics, error messages.
- `yarina-config-svc/doc/readme.md`, `doc-ru/readme.md`, `service_configuration.md`
  (EN/RU) — VCS section and links to the new docs.
- `demo/compose/git-server-config-repo.md` — demo VCS config repo layout.

#### New dependencies

- `org.eclipse.jgit:org.eclipse.jgit` and `org.eclipse.jgit.ssh.apache` (JGit 6.7.0) —
  Git transport for `GitVcsClient`.
- `tools.jackson.dataformat:jackson-dataformat-yaml` — YAML parsing for VCS config files.
- `THIRD-PARTY-NOTICES` updated accordingly.

### Changed

- **Version 0.9.0 → 0.10.0** for all modules, Docker images and Helm chart image tags.
- **`yarina-ui-svc`** `VcsSection.jsx` — redesigned to tabbed layout (VCSLog / object
  logs), vertical splitter and error column.

---

## [0.9.0] — 2026-08-28

### Added

#### New modules — credential providers

- **`yarina-credential-providers-jdbc`** — shared, Spark-independent secret resolution library (no Spring dependency; Spring Boot artifacts are declared `provided`):
  - `SecretProvider` SPI and the `SecretResolver` helper (`hasProvider`, `resolvePassword`, `sanitize`, `resolveAndSanitize`)
  - HTTP clients `VaultHttp` (OpenBao/Vault; token via `VAULT_TOKEN` env or Kubernetes Service Account auth) and `LockboxHttp` (Yandex Cloud Lockbox; IAM token via Instance Metadata or authorized key file `YC_AUTH_KEY_PATH`)
  - `SecretCache` — in-memory cache, 5-minute TTL per JVM
  - JDBC providers `BaoJdbcSecretProvider` (KV v2) and `YcLockboxJdbcSecretProvider`
  - `YarinaSecurityContext` for resolving secrets inside Spark closures on Executors
- **`yarina-credential-providers-spark`** — Spark-specific credentials, resolved on Driver and Executors:
  - `YarinaSecureJDBCTableCatalog` — secure replacement for Spark's `JDBCTableCatalog`: resolves the DB password via `SecretResolver` at Driver + Executors and masks the original exception
  - S3 providers `BaoS3CredentialsProvider` / `YcLockboxS3CredentialsProvider` for Spark S3A
- **`yarina-spark-credential-providers`** split into the two modules above; the resulting jars (`yarina-credential-providers-jdbc-0.9.0.jar`, `yarina-credential-providers-spark-0.9.0.jar`) are copied into the Spark image

#### Runtime secret resolution

- **`JdbcConnectionFactory`** (`yarina-task-executor-api`) — resolves the DB password through `SecretResolver` when the datasource `service.properties` contains `secretProvider`; the security options are stripped before the map reaches the JDBC driver; unchanged when no provider is configured (backward compatible)
- **`yarina-task-executor-api`** now depends on `yarina-credential-providers-jdbc`

#### OpenBao / Vault integration in the demo

- **Docker Compose**: `openbao` service (`quay.io/openbao/openbao:2.0`) with the init script `demo/compose/conf_infra/openbao/init.sh`:
  - dev server, KV v2 secrets engine, seeding `kv/yarina/database` and `kv/infrastructure/minio`
  - read-only policy `yarina-spark-readonly`, scoped token `yarina-spark-token`
  - `VAULT_TOKEN` env added to `spark-master`, `spark-worker-1`, `spark-history`, `task-executor-svc-database`; healthcheck + `depends_on` wiring
- **`demo/compose/conf_infra/spark-defaults.conf`**:
  - `processingdb` catalog switched to `YarinaSecureJDBCTableCatalog` + `BaoJdbcSecretProvider` (`secret-key: kv/data/yarina/database:password`) — plaintext PostgreSQL password removed
  - S3 credentials moved from hardcoded `spark_user`/`spark_pwd` to `BaoS3CredentialsProvider` reading `kv/data/infrastructure/minio` from OpenBao
- **Datasource configs** (`demo/compose/conf/datasources/processingdb.json`, `demo/k8s/conf/datasources/processingdb.json`) — `password` replaced by provider options (`secretProvider`, `secret-key`, `vault-url`)
- **Kubernetes umbrella chart** `yarina-management`:
  - `openbao:` section in `values.yaml` (image, env with `YARINA_DB_PASSWORD`, `MINIO_ROOT_PASSWORD`, `BAO_DEV_ROOT_TOKEN_ID`, `BAO_TOKEN`; optional `valueFrom.secretKeyRef` support)
  - new templates: `openbao-configmap` (init script placeholder for `init.sh`), `openbao-deployment` (`BAO_ADDR` → `http://<release>-openbao:8200`, exec `bao status` probes), `openbao-service` (ClusterIP:8200)
- **Spark image** `docker/yarina-spark-aws` — provider jars added to `/opt/spark/jars`, version 0.9.0
- **yarina-ui-svc** — OpenBao added to the services topology (health-check `/v1/sys/health`, vertex, edge)

#### Documentation

- `doc/security/security.md` + `doc-ru/security/security.md` — new section "Secrets for data connections (credential providers)": option contract (`secretProvider`, `secret-key`, `vault-url`, `vault-role`, `vault-k8s-auth-path`, `secret-id`, `secret-version`), where to configure (`spark-defaults.conf` / datasource `service.properties`), OpenBao/Vault and Yandex Cloud Lockbox setup, security guarantees (secrets are never logged, masked errors, 5-minute cache); overview and configuration reference updated
- `yarina-credential-providers-spark` README (EN/RU) — configuration, deploying to Spark (`--jars`), caching / timeouts / troubleshooting
- `yarina-task-executor-svc` docs (EN/RU):
  - `processors.md` — Spark processor architecture updated to the actual code (deploy logic inlined, `deploy.clusterUrl` / `deploy.mainClass` / `deploy.appResource`), new "Secrets in Spark tasks" section
  - `properties.md` — spark processor properties (`maxWaitToRunningStateTimeoutMs`, `sparkJobStatusCheckIntervalMs`) and datasource provider options
  - `readme.md` — processor parameters, JDBC secret resolution, `VAULT_TOKEN` / `YC_AUTH_KEY_PATH` required settings
  - `TaskProcessors` UML diagram regenerated
- `demo/compose/README-INSTALL.md`, `demo/k8s/README-INSTALL.md` — micro-fixes (load.sh command, Keycloak section relocation)

### Changed

- **Version 0.8.0 → 0.9.0** for all modules, Docker images and Helm chart image tags

### Fixed

- **Stale documentation** referencing the removed `AbstractSparkDeployTaskProcessor` / `SparkRestDeployFactory` — processors.md (EN/RU) and the `TaskProcessors` UML diagram corrected to the current architecture

---

## [0.8.0] — 2026-08-26

### Changed

#### Framework upgrade
- **Spring Boot 3.4.2 → 4.1.1** — major version bump across all modules
- **JUnit 4.13.2 → JUnit Jupiter 6.1.3** — migrated from `junit:junit` to `org.junit.jupiter:junit-jupiter-api`; commented-out vintage engine for backward compatibility
- **SLF4J** — version now managed by Spring Boot parent (removed explicit `2.0.16`)

#### New dependencies
- `org.springdoc:springdoc-openapi-starter-webmvc-ui:3.1.0` — OpenAPI / Swagger UI (config-svc, scheduler-svc)
- `net.logstash.logback:logstash-logback-encoder:8.1` — structured JSON logging (config-svc, scheduler-svc, state-svc, task-executor-svc, task-proxy-for-spark)
- `org.testcontainers:testcontainers-bom:1.20.4` — BOM import for integration tests
- `org.apache.kafka:kafka-testcontainers:1.19.3` — Kafka testcontainers version property

#### Removed
- `junit:junit:4.13.2` — replaced by JUnit Jupiter
- `log4j.properties` files (config-svc, scheduler-svc, task-executor-svc) — replaced by `logback-spring.xml`
- `AbstractSparkDeployTaskProcessor` — logic inlined into `SparkStandAloneClusterTaskProcessor`

### Added

#### Keycloak security — OAuth2 Resource Server / Client
All backend services now authenticate via Keycloak (OAuth2 Bearer token validation):

- **`yarina-common-health`** — shared security infrastructure:
  - `AuditLoggingFilter` — logs incoming request details
  - `BearerTokenClientHttpRequestInterceptor` — attaches OAuth2 access token to outbound REST calls
  - `KeycloakRoleConverter` — maps Keycloak realm roles to Spring Security authorities
  - `RestClientSecurityConfiguration` — configures `RestClient` with token relay
  - `TestSecurityConfiguration` — test-only security config for health controller tests
  - `KeycloakRoleConverterTest`
- **`SecurityConfig`** added to: `yarina-config-svc`, `yarina-scheduler-svc`, `yarina-state-svc`, `yarina-task-executor-svc`, `yarina-task-proxy-for-spark`, `yarina-ui-svc`
- **`SecurityConfigTest`** added to: `yarina-config-svc`, `yarina-scheduler-svc`

#### OpenAPI
- **`OpenApiConfig`** — Swagger UI endpoints added to `yarina-config-svc`, `yarina-scheduler-svc`

#### yarina-ui-svc
- **`UserController`** — `/api/user` endpoint returning authenticated user info (name, email, roles)

#### yarina-config-svc
- **`SparkRestClientConfiguration`** — REST client config for Spark Proxy communication

#### Logging
- **`logback-spring.xml`** added to all services (config-svc, scheduler-svc, state-svc, task-executor-svc, task-proxy-for-spark), replacing `log4j.properties`

#### Security documentation
- `doc/security/security.md` — interservice security architecture (EN)
- `doc-ru/security/security.md` — русская версия
- PlantUML diagrams: `interservice-security.puml`, `ui-security.puml`, `spark-apps-security.puml`

#### Demo & infrastructure
- **Docker Compose** — Keycloak service added (image `quay.io/keycloak/keycloak:26.0`, import realm, healthcheck)
- **Keycloak realm** — `demo/compose/conf_infra/security/realms/yarina-realm.json` (clients: `yarina-ui-client`, `yarina-internal-client`; roles: `USER`, `ADMIN`; demo users: `de_view`, `de_editor`)
- **Keycloak schema init** — `demo/compose/conf_infra/security/init_keycloak_schema.sql`
- **K8s Helm charts** for Keycloak:
  - `keycloak-deployment` — Keycloak pod with `start-dev --import-realm`
  - `keycloak-service` — ClusterIP:8085
  - `keycloak-db-init-configmap` — `CREATE SCHEMA IF NOT EXISTS keycloak`
  - `keycloak-realm-configmap` — realm import via `.Files.Get`
- **K8s services** — wait-for-keycloak initContainer + `KEYCLOAK_ISSUER_URI` / `KEYCLOAK_INTERNAL_CLIENT_SECRET` env vars on all backend deployments
- **Spark driver env** — `spark.kubernetes.driverEnv.KEYCLOAK_ISSUER_URI` + `KEYCLOAK_INTERNAL_CLIENT_SECRET` in `spark-defaults-configmap`
- **`tunnels.bash`** — added `keycloak 8085:8085` port-forward
- **`README-INSTALL.md`** (k8s) — Keycloak setup instructions (`/etc/hosts`, admin console, demo users)
- **Demo screenshots** — `demo/img/*.png` (lineage, relations, schedules, pipeline DAG, spark jobs, states, topology-state)
- **`README-SCENARIO.md`** — updated with screenshot references
- **`.utils/kafka/topic-get-messages.bash`** — utility for reading Kafka topic messages

#### yarina-task-executor-svc
- **`SparkStandAloneClusterTaskProcessor`** rewritten — expanded submission handling with improved error recovery and status synchronization

### Fixed
- **Health controller tests** — added `TestSecurityConfiguration` to `HealthControllerTest` and `HealthControllerCustomPathTest` to resolve missing security context in tests

---

## [0.7.0] — 2026-08-19

### Added

#### New modules
- **`yarina-ui-svc`** — web UI service
  - Spring Boot backend (`/api/catalog`, `/api/schedules`, `/api/services`, `/api/spark-proxy`, `/api/states`) aggregating config-svc, scheduler-svc, state-svc and task-proxy-for-spark
  - React frontend served from static resources (Vite build): Catalog tree, dataset lineage, model/DDL scripts, relations (ER) view, schedules + pipeline DAG, services topology, spark submissions, dataset state control
  - Configurable service graph via `yarina.ui.services/edges/vertices` (`UiServiceProperties`)
  - `HealthChecker` for services availability, `GlobalExceptionHandler`
- **`yarina-common-health`** — shared liveness/readiness endpoints `/healthz` `/readyz` (paths configurable via `yarina.health.liveness-path` / `readiness-path`), applied to all services
- **`yarina-task-proxy-for-spark-rest-client`** — REST client for the spark proxy submission query API

#### yarina-task-proxy-for-spark — submission querying
- **`SparkSubmissionQueryController`** `/api/v1/spark-proxy-submissions` — list submissions filtered by `status`, `dateFrom`/`dateTo`, cursor pagination via `lastId` + `limit` (max 100), plus per-submission spark-properties endpoint
- **`SparkProxyService`** — `getSubmissions`, `getStatus`, `getSparkProperties`, `kill`, `killAll`, `clear` (locks all rows, kills running, deletes DB records)
- **DTOs** — `SparkProxySubmissionDTO`, `SparkProxySubmissionPropertiesDTO`, `SparkProxySubmissionsRequest`, `SparkProxySubmissionsMeta`, `SparkProxySubmissionsResponse`
- **`SparkSubmissionRepository.findSubmissions`** — native query with `TypedParameterValue` for status/date-range/cursor filters
- `SparkSubmission` entity updates (message, submissionId handling)

#### Config service
- **Data lineage** — `DataLineageController` (`/v1_0/configs/lineage/datasets/{keyName}`), `DataSetLineageService` (BFS over dataset dependencies), `DataSetLineageDTO`
- **Task templates** — `TaskTemplateController` CRUD (`/v1_0/configs/tasks`), `TaskTemplate` entity rework
- **`DatabaseProtocol`** enum added to `DataSourceDTO`/datasource configuration
- **Schedule headers** — `ScheduleHeaderDTO` support in `ScheduleService`
- **`TaskDTOValidator`** in `yarina-validators`
- Docs: `lineage.md`, `metadata_relationships.puml` diagram, updated content_configuration docs

#### Scheduler service
- **`ScheduleInstanceDAGController`** + **`ScheduleInstanceDAGService`** — DAG of a schedule instance (`/v1_0/schedule/dag/id={id}`)
- **Max retries control** — `ScheduleTaskInstance.maxRetries` (default -1), passed from `TaskDTO` via `ScheduleTaskInstanceFactory`; `ScheduleTaskInstanceService` stops retrying when `reTryNum >= maxRetries`
- **`SchedulerTaskRetryProperties`** — `lag-when-failed` (10s), `lag-when-config-failed` (240s) configurable retry delays

#### REST clients
- `SchedulerRestClientApi` — `getAllByInterval`, `getScheduleInstanceDAGDTOById`
- `SparkProxyRestClientApi` — `createSubmission`, `getStatus`, `getSubmissions`, `getSparkProperties`, `killSubmission`, `killAllSubmissions`, `clearCompleted`
- `ConfigRestClientApi`, `StateRestClientApi` — updated endpoints

#### Common
- New DTOs — `ScheduleInstanceDAGDTO`, `ScheduleScenarioActInstanceDTO`, `ScheduleTaskInstanceDTO`, `DataSetLineageDTO`
- **`DtoMergeUtils`** — field-level merge for config DTOs
- `DriverDTO` moved to `configs.schedule` package
- `DataSetStateResponseDTO` renamed to `DataSetWrongStateResponseDTO`
- `SQLTemplateFactory` moved from `yarina-common` to `yarina-task-executor-api`
- `Endpoint` constants for lineage, task templates, schedule DAG

#### Demo & infrastructure
- New Helm chart `yarina-management-ui-svc`
- Demo task templates: `begin.json` (`lockedStateTaskProcessor`), `check.json` (`dependencyCheckStateTaskProcessor`), `prepare-jdbc.json` (`jdbcTaskProcessor` + `createTableSQLProcessorBody`)
- Demo configs updated (datasources with `databaseProtocol`, schedules, scenario-act-templates) for compose and k8s
- Docker: images bumped to 0.7.0, `build.bash` version checks, updated spark-aws image
- `doc/nexttimedev/openmetadata` — OpenMetadata integration diagrams (classCurrent, omdClass, sendtoomd)

### Changed
- `yarina-config-svc` — task storage refactored: `TaskAbstract`/`ScenarioActTask` replaced by `Task` + `TaskProcessorArg` entities (`TaskRepository`, `TaskService`, `TaskProcessorArgRepository`, `TaskNotFoundException`); `Driver` entity removed in favor of DTO/driver service
- `yarina-scheduler-svc` — `ScheduleTaskInstanceService` retry semantics driven by `maxRetries`; `ScheduleInstanceController` interval queries
- All services — health check configuration (`yarina.health.*`)

### Fixed
- Proxy `getStatus` returns `NOT_FOUND` for missing submissions
- Proxy kill/clear of queued (submissionId == null) tasks — removed from DB instead of failing on cluster
- `SparkSubmission` status/message deserialization in query DTOs

---

## [0.6.0] 2026-07-30

### yarina-task-proxy-for-spark — major refactoring & new schedulers

- **`/clear` endpoint redesigned**: now `claimAllTasks(10000)` locks all non-locked rows, kills running tasks (SUBMITTED/RUNNING), calls `clearCompleted()` for terminal tasks, deletes all from DB, then calls `adapter.postClear()`
- **Three independent schedulers** added (all `ScheduledExecutorService`-based):
  - `SubmissionScheduler` — claims WAITING tasks via `claimNextTask()`, dispatches `spark-submit` via `SparkLauncher`, records metrics
  - `ClusterStatusScheduler` — inspects non-terminal tasks via `claimIncompleteTasks()`, calls `adapter.getSubmissionStatus()`, syncs DB with cluster state
  - `CleanupScheduler` — claims terminal records older than `retentionSeconds` via `claimForCleanup()`, calls `adapter.clearCompleted()`, bulk DELETE
- **`clearCompleted()` moved to `SparkAdapterBase`** as stub returning `success=true`. Override kept only in `KubernetesSparkAdapter` (deletes driver pod). Removed overrides from `StandaloneSparkAdapter`, `YarnSparkAdapter`, `MesosSparkAdapter`
- **`postClear()` added** to `SparkAdapter` interface as `default` empty method. `StandaloneSparkAdapter` overrides it to call real standalone REST `/v1/submissions/clear` (404/405 tolerated)
- **`SubmissionScheduler.claimNextTask()`** — fixed return type handling (JPA native query can return `Object[]` or `Object[][]`)
- **`SparkMetrics`** — custom Prometheus metrics (Counter, Timer with p50/p95/p99)
- **`MetricsConfig`** — `MeterRegistryCustomizer` + `sparkLauncherExecutor` (virtual threads)
- **Regex patterns externalized** to `application.yml` via `submission-id-pattern` config per adapter (Standalone, YARN, K8s)
- **`SparkAdapterBase.buildSparkLauncher()`** — `setMainClass()` before `setConf()` so `--conf spark.app.name=...` takes priority
- **`KubernetesSparkAdapter.extractSubmissionId()`** — regex `(?:driver\s+)?pod name:\s+([a-zA-Z0-9\-]+-driver)` with `CASE_INSENSITIVE`, works with Spark 3.5.8 (`pod name:`) and older (`driver pod name:`) formats
- **`KubernetesSparkAdapter.findDriverPodName()`** — switched from `labelSelector` to `readNamespacedPod()` to avoid K8s 63-char label value limit; `submissionId` IS the pod name
- **Output logging** in `extractSubmissionId()` on extraction failure (first 2000 chars)
- **`SparkConfUtil.unSparkConf()`** — fix ordering: `extractSparkConFromTaskConf()` called **before** `unSparkConf()` in `SparkStandAloneClusterTaskProcessor` to preserve task-level `spark.*` properties
- **`SparkSubmissionRepository`** — added `claimAllTasks(batchSize)`, `claimIncompleteTasks(batchSize)`, `claimForCleanup(batchSize, retentionSeconds)`, `deleteAllIds(ids)`
- **`SparkSubmission` entity** — added `RUNNING`, `KILLED`, `ERROR` statuses; `isFinalStatus()` helper
- **`SubmissionResponse`** — renamed from `CreateSubmissionResponse`, added `success()` field
- **`ExternalStatus`** — added `fromInternal()` for cluster status mapping
- **`GlobalExceptionHandler`** — unified error handling for `CreateErrorException`
- **Helm chart** `demo/k8s/yarina-management-helm-charts/yarina-task-proxy4spark/` — new chart for the proxy service
- **Dockerfile** `docker/yarina-task-proxy4spark/` — multi-stage build with `jar-with-dependencies`
- **README** (EN/RU) — rewritten with scheduler descriptions, architecture updates
- **PlantUML diagrams** — `sequence-cleanup.puml`, `activity-inspectStatus.puml` added; existing diagrams updated

### yarina-task-executor-svc — cleanup & fixes

- **Removed `K8sSparkNativeTaskProcessor`** and all k8s-native classes (`K8sClientService`, `K8sConfigService`, `K8sPodStatusWatcher`, `PodPhase`, `PodUtilService`) — not used
- **Removed `SourceConfUtil`** from yarina-jinjava
- **`ExecuteService`** — fixed NPE on uninitialized `JinJavaUtils`
- **`processors.md`** — updated to reflect current architecture (removed references to non-existent processors, added `AbstractSparkDeployTaskProcessor` and `SparkRestDeployFactory` descriptions)

### Demo & infrastructure

- **Helm charts**: all services updated to 0.5.0; `yarina-task-proxy4spark` chart added
- **Docker Compose**: updated Spark templates, proxy port mappings
- **Dockerfiles**: `build.bash` for all images; fixed `yarina-spark-aws` base image to `spark:3.5.8-scala2.12-java17-ubuntu`
- **K8s scripts**: `install.bash`, `setup-default.bash`, `tunnels.bash`, `remove_images.bash` updated

---

## [0.5.0] — 2026-06-23

### Added
- **`yarina-task-proxy-for-spark`** — new module: REST API proxy for Spark Submit with PostgreSQL-backed task queue
  - Four adapters: Standalone, Kubernetes, YARN, MESOS
  - `SubmissionScheduler` with `ScheduledExecutorService`, `FOR UPDATE SKIP LOCKED`
  - `SparkLauncher`-based spark-submit execution
  - Prometheus metrics via Micrometer
  - Virtual threads (`spring.threads.virtual.enabled=true`)
- **Apache 2.0 license headers** applied across all source files
- **THIRD-PARTY-NOTICES** — third-party dependency notices

### Changed
- License from AGPL-3.0 to Apache 2.0

---

## [0.4.0] — 2026-06-20

### Added
- **Spark DQ module** (`yarina-task-executor-spark-dq-app`) — data quality validation as Spark job
- **Spark Dataset module** (`yarina-task-executor-spark-dataset-app`) — dataset processing as Spark job
- **`ScenarioActTemplate`** configuration in config-svc

### Changed
- Spark version bumped to 3.5.8
- Refactored `SparkRestClientApi` — unified status response handling

---

## [0.3.0] — 2026-04-23

### Added
- **Spark K8s native task processor** — initial (later removed)
- **Spark REST client** (`yarina-spark-rest-client`) — client for Spark Standalone REST API
- **Demo helm charts** for all services

### Fixed
- Status response deserialization in `SparkRestClientApi`

---

## [0.2.0] — 2025-07-13

### Added
- **State service** (`yarina-state-svc`) — manages dataset increment states (LOCKED, SUCCESS, etc.)
- **State processors**: `LockedStateTaskProcessor`, `SuccessStateTaskProcessor`, `DependencyCheckStateTaskProcessor`
- **State REST client** (`yarina-state-rest-client`)

### Changed
- `AbstractSparkDeployTaskProcessor.deploy()` — waits for RUNNING state with 2-minute timeout, then for final status

---

## [0.1.1] — 2025-05-06

### Fixed
- Documentation updates

---

## [0.1.0] — 2024-06-16

### Added
- Initial project structure
- **Core modules**:
  - `yarina-common` — shared DTOs, utils (`SparkConfUtil`, `Coalesce`, etc.)
  - `yarina-jinjava` — Jinja template engine integration
  - `yarina-common-rest-client`, `yarina-config-rest-client`, `yarina-scheduler-rest-client`, `yarina-task-executor-rest-client`
- **Configuration service** (`yarina-config-svc`) — manages datasources, datasets, drivers, scenario templates
- **Scheduler service** (`yarina-scheduler-svc`) — manages schedules and task delivery via Kafka
- **Task executor service** (`yarina-task-executor-svc`) — executes tasks with JDBC and Spark processors
- **Spark API** (`yarina-task-executor-spark-api`) — shared Spark session configuration
- **CLI** (`yarina-cli`) — command-line interface for configuration management
- **UI** (`yarina-ui-svc`) — web UI placeholder
- **Validators** (`yarina-validators`) — validation utilities
- **Docker Compose** (`demo/compose/`) — development environment with PostgreSQL, MinIO, Hive Metastore
- **K8s helm charts** (`demo/k8s/yarina-management-helm-charts/`) — deployment charts for all services
- **PlantUML diagrams** in each module
