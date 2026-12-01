# Yarina Task Proxy for Spark

REST API proxy for Spark Submit requests with a PostgreSQL-backed task queue, supporting multiple cluster types (Standalone, Kubernetes, YARN, MESOS) and concurrent execution across multiple service instances.

## Overview

The service acts as a proxy between clients and Apache Spark clusters. It accepts Spark submission requests via a REST API (compatible with the [Spark Standalone REST API](https://spark.apache.org/docs/latest/submitting-applications.html#spark-submit-programmatic-interface)), queues them in PostgreSQL, and a scheduler dispatches them to the appropriate cluster using the adapter pattern.

**Key features:**

- REST API compatible with the Spark Standalone REST API format
- PostgreSQL-backed task queue with `FOR UPDATE SKIP LOCKED` for multi-instance dispatch and `FOR UPDATE NOWAIT` row locks for safe concurrent kill
- Single adapter selected at startup via configuration
- Adapter pattern for cluster-specific operations (kill, status, clear)
- External status model following the Spark REST API standard
- [Spark Launcher](https://mvnrepository.com/artifact/org.apache.spark/spark-launcher_2.12/3.5.8) for spark-submit execution
- Virtual Threads for non-blocking spark-submit execution (`spring.threads.virtual.enabled=true`)
- OpenMetrics (Prometheus) metrics via `spring-boot-starter-actuator` + `micrometer-registry-prometheus`

## Architecture

```
┌─────────────┐     ┌──────────────┐     ┌────────────┐     ┌──────────────┐
│   Client    │────▶│  Controller  │────▶│   Service  │────▶│  PostgreSQL  │
│(spark-submit)│   │  /v1/submit  │     │            │     │   (queue)    │
└─────────────┘     └──────────────┘     └──────┬─────┘     └──────────────┘
                                                │
                                                ▼
                                         ┌──────────────┐     ┌────────────┐
                                         │  Scheduler   │────▶│ SparkMetrics│
                                         │ (@Scheduled) │     │ (Prometheus)│
                                         └──────┬───────┘     └────────────┘
                                                │
                                                ▼
                                         ┌──────────────────┐
                                         │sparkLauncherExecutor│
                                         │ (Virtual Threads) │
                                         └────────┬─────────┘
                                                  │
                                                  ▼
                                         ┌──────────────┐     ┌─────────────┐
                                         │   Adapter    │────▶│   Cluster   │
                                         │(Standalone/  │     │   (API)     │
                                         │  K8s/YARN/…) │     └─────────────┘
                                         └──────────────┘
```

## Modules

| Module | Description |
|--------|-------------|
| `yarina-task-proxy-for-spark-api` | DTOs (`CreateSubmissionRequest`, `CreateSubmissionResponse`, `SubmissionStatusResponse`, `ExternalStatus`) |
| `yarina-task-proxy-for-spark` | Service implementation (controller, service, adapters, scheduler, metrics) |

## API Endpoints

Base path: `/v1/submissions`

| Method | Endpoint | Description |
|--------|----------|-------------|
| `POST` | `/create` | Submit a new Spark job (saves to DB, returns `WAITING`) |
| `GET` | `/status/{submissionId}` | Get the last stored status by proxy ID (no cluster call) |
| `POST` | `/kill/{submissionId}` | Cancel one submission; see [Kill and clear semantics](#kill-and-clear-semantics) |
| `POST` | `/killall` | Kill every submission in a non-final status |
| `POST` | `/clear` | Delete terminal submissions older than the retention period; requires `<domain>:CONTROL` |

### ID Model

The service uses a dual-ID model:

- **`submissionId`** (external) — proxy ID (`spark_submissions.id`), returned to the client in all API responses. This is what the client uses to query status, kill, etc.
- **`realSubmissionId`** (internal) — actual Spark driver ID (`spark_submissions.submission_id`, e.g. `driver-abc-123`), stored internally and used for communication with the cluster. Parsed from spark-submit stdout/stderr output via adapter-specific `extractSubmissionId()` regex.

The client always works with the proxy `submissionId`. The real Spark submission ID is resolved internally by the adapter layer.

## Request / Response Format

### POST /create

```json
// Request
{
  "action": "CreateSubmissionRequest",
  "appResource": "s3a://bucket/app.jar",
  "mainClass": "com.example.Main",
  "sparkProperties": {
    "spark.app.name": "my-app",
    "spark.executor.instances": "4"
  },
  "appArgs": ["--date", "2024-01-01"],
  "environmentVariables": {
    "AWS_ACCESS_KEY_ID": "..."
  }
}

// Response
{
  "action": "CreateSubmissionResponse",
  "message": "WAITING",
  "submissionId": "42",
  "success": true
}
```

### GET /status/{submissionId}

`getStatus()` reads the stored row from `spark_submissions`; it does not call the cluster. `driverState` contains the last known external status, and `message` contains the original Spark submission ID and the stored message.

```json
// While in queue
{
  "action": "StatusResponse",
  "message": "Original submissionId: null, submission message: WAITING",
  "submissionId": "42",
  "success": true,
  "driverState": "WAITING"
}

// After the status scheduler has polled the cluster
{
  "action": "StatusResponse",
  "message": "Original submissionId: driver-20240101120000-0001, submission message: RUNNING",
  "submissionId": "42",
  "success": true,
  "driverState": "RUNNING"
}
```

If the row does not exist, the response has `message="NOT_FOUND"`, `success=false` and `driverState="UNKNOWN"`.

### Error responses

`GlobalExceptionHandler` maps exceptions to a `SubmissionResponse` with `action="ErrorResponse"` and `success=false`:

| Exception | HTTP status | Message |
|---|---|---|
| `ForbiddenException` | `403` | The exception message (for example, a missing `CONTROL` role). |
| `IllegalArgumentException` | `400` | The exception message (for example, an invalid status filter). |
| Any other exception | `500` | `Internal error: <message>` |

The generic 500 message is in English and includes the exception message; the full stack trace is written to the service log.

## Kill and clear semantics

### POST /kill/{submissionId}

Kill runs in one transaction and first locks the row with `SELECT ... FOR UPDATE NOWAIT` (`findByIdLockNoWait`). The outcome depends on the current status:

| Current state | Action | Response |
|---|---|---|
| Row does not exist | — | `success=false`, `message="NOT_FOUND"` |
| Row is locked by another transaction | — | `success=false`, `message="Submission is already being processed by another process"` (HTTP `200`) |
| `WAITING` | Status becomes `KILLED`, message `Killed while waiting in queue`. No cluster call. | `success=true`, `message="KILLED"` |
| `FINISHED`, `KILLED`, `FAILED`, `ERROR` | No change. | `success=false`, `message="Submission is already in final status: <STATUS>"` |
| Non-final but `submissionId` is `null` | No change. | `success=false`, `message="Submission has no external submissionId, cannot kill"` |
| `SUBMITTED`, `RUNNING`, `UNKNOWN` with a real `submissionId` | Calls `adapter.killSubmission(submissionId)`. On success the status becomes `KILLED` with message `Killed in Spark`. | `success=true`, `message="KILLED"` |
| Adapter reports failure | Transaction is marked rollback-only; the row is unchanged. | `success=false`, `message="Failed to kill submission: <adapter message>"` |
| Adapter throws | Transaction is rolled back and the exception is propagated. | HTTP `500` with `Internal error: <message>` |

Kill **does not delete** the row anymore. Cancelled and terminal records stay in `spark_submissions` until [cleanup](#3-cleanupscheduler--garbage-collection) removes them after the retention period. `WAITING` rows are no longer deleted either; they are marked `KILLED` so the history and the status API remain consistent.

### POST /killall

`killAll()` loads the IDs of every submission in a non-final status (`WAITING`, `SUBMITTED`, `RUNNING`, `UNKNOWN`; `ExternalStatus.NOT_FINAL_STATUSES`), ordered by `created_at`, and calls `kill(id)` for each.

- The response is always `success=true` with `message="KILLED <n> tasks"`, where `<n>` is the number of **selected** rows, not the number of successful kills.
- Individual failures are returned by `kill()` but not aggregated.
- An exception thrown by `kill()` (for example, from the adapter) aborts the remaining loop and is handled as HTTP `500`.

### POST /clear

`clear()` is the same operation the cleanup scheduler runs. In one transaction it:

1. claims up to `cleanup.batch-size` rows with a final status (`FINISHED`, `KILLED`, `FAILED`, `ERROR`) whose `updated_at` is older than `cleanup.retention-seconds`, using `FOR UPDATE SKIP LOCKED`;
2. calls `adapter.clearCompleted(submissionId)` for each row;
3. deletes only the rows the adapter reports as successfully cleared.

Rows that fail to clear stay in place and are retried on the next cycle. The endpoint requires a `<domain>:CONTROL` authority; otherwise it returns HTTP `403`.

The response has `action="clear"`, empty `message`/`submissionId`, and `success=true` when the transaction committed. Cleanup exceptions are caught and logged, so a failed run returns `success=false` with HTTP `200`.

## Status Model

### External statuses (API responses — Spark REST API standard)

| Status | Description |
|--------|-------------|
| `WAITING` | Application registered on Master but waiting for resources (workers/cores), or scheduler hasn't reached it yet, or is currently processing it |
| `SUBMITTED` | `spark-submit` accepted the application; it is not running yet |
| `RUNNING` | Application is running and actively executing tasks |
| `FINISHED` | Application completed successfully |
| `FAILED` | Application failed |
| `KILLED` | Application was forcibly stopped |
| `UNKNOWN` | Application state is unknown |
| `ERROR` | Proxy-side terminal failure (for example, `spark-submit` failed). Not part of the Spark REST API standard. |

Terminal statuses are `FINISHED`, `KILLED`, `FAILED` and `ERROR` (`ExternalStatus.isFinalStatus`). Everything else (`WAITING`, `SUBMITTED`, `RUNNING`, `UNKNOWN`) is non-final and is eligible for `/killall` and status inspection.

### Internal statuses (database / scheduler)

| Status | Description |
|--------|-------------|
| `WAITING` | Task is in queue, not yet claimed by scheduler |
| `SUBMITTED` | `spark-submit` completed successfully (exit code 0); the job is registered or running in the cluster |
| `RUNNING` | Cluster reports the application as running |
| `FINISHED` | Cluster reports success |
| `KILLED` | Cancelled via `/kill`, `/killall`, or reported as `KILLED` by the cluster |
| `FAILED` | `spark-submit` failed or cluster reports failure |
| `ERROR` | `spark-submit` failed at the proxy level or the submission could not be created |
| `UNKNOWN` | The cluster response could not be mapped; also set when status inspection throws |

### Internal → External mapping

| Internal | External |
|----------|----------|
| `WAITING` | `WAITING` |
| `SUBMITTED` | `SUBMITTED` |
| `RUNNING` | `RUNNING` |
| `FINISHED` | `FINISHED` |
| `FAILED` | `FAILED` |
| `KILLED` | `KILLED` |
| `ERROR` | `ERROR` |
| `UNKNOWN` | `UNKNOWN` |

`ExternalStatus.fromInternal()` is an identity mapping with a fallback to `UNKNOWN` for a null or unknown value.

### Cluster-specific status mapping

**Kubernetes** (pod phase → external):

| Pod Phase | External |
|-----------|----------|
| `Pending` | `SUBMITTED` |
| `Running` | `RUNNING` |
| `Succeeded` | `FINISHED` |
| `Failed` | `FAILED` |

**YARN** (application state → external):

| YARN State | External |
|------------|----------|
| `NEW`, `NEW_SAVING`, `SUBMITTED`, `ACCEPTED` | `SUBMITTED` |
| `RUNNING` | `RUNNING` |
| `FINISHED` | `FINISHED` |
| `FAILED` | `FAILED` |
| `KILLED` | `KILLED` |

**Standalone** — mapped via `fromStandaloneState()` (driver state from Spark Master REST API):

| Driver state | External |
|--------------|----------|
| `SUBMITTED`, `RELAUNCHING` | `SUBMITTED` |
| `RUNNING` | `RUNNING` |
| `FINISHED` | `FINISHED` |
| `FAILED`, `ERROR` | `FAILED` |
| `KILLED` | `KILLED` |
| anything else | `UNKNOWN` |

## Adapter Selection

The adapter is selected at startup via `yarina.task.proxy4spark.adapter`:

| Value | Adapter |
|-------|---------|
| `standalone` | `StandaloneSparkAdapter` |
| `k8s` / `kubernetes` | `KubernetesSparkAdapter` |
| `yarn` | `YarnSparkAdapter` |
| `mesos` | `MesosSparkAdapter` |

## Adapters

| Adapter | Implementation | Cluster API | URL Configuration |
|---------|---------------|-------------|-------------------|
| `StandaloneSparkAdapter` | SparkLauncher + REST (RestClient) | Spark Master REST API | `yarina.task.proxy4spark.standalone.rest-url` |
| `KubernetesSparkAdapter` | SparkLauncher + Kubernetes Java client 27.0.0 | K8s API (pods) | `yarina.task.proxy4spark.k8s.rest-url` |
| `YarnSparkAdapter` | SparkLauncher + REST (RestClient) | YARN ResourceManager REST API | `yarina.task.proxy4spark.yarn.rest-url` |
| `MesosSparkAdapter` | Stub (not implemented) | — | — |

### SparkAdapter Interface

```java
public interface SparkAdapter {
    String createSubmission(CreateSubmissionRequest request) throws CreateErrorException;
    SubmissionResponse killSubmission(String submissionId);
    SubmissionStatusResponse getSubmissionStatus(String submissionId);
    SubmissionResponse clearCompleted(String submissionId);
    default void postClear() {}
}
```

Adapters no longer implement bulk kill. `SparkProxyService.killAll()` selects the non-final IDs and calls `kill(id)` for each, so each adapter only needs single-submission `killSubmission`. `postClear()` is a default no-op hook (Standalone posts to the real `/v1/submissions/clear`); the current `clear()` path does not call it.

Adapter-specific kill and clear behaviour:

| Adapter | `killSubmission` | `clearCompleted` |
|---|---|---|
| Standalone | `POST /v1/submissions/kill/{submissionId}`; network/API error → `success=false`. | Inherited default: immediately returns `success=true`. |
| YARN | Looks up the application, then `DELETE /ws/v1/cluster/apps/{id}`; missing application or error → `success=false`. | Inherited default: `success=true`. |
| Kubernetes | Finds the driver pod by submission ID and deletes it; if the pod is already gone → `success=true`; API error → `success=false`. | Delegates to `killSubmission`, so a missing pod is also treated as success. |
| Mesos | Not implemented → `success=false`. | Inherited default: `success=true`. |

All adapters extend `SparkAdapterBase`, which provides:
- `defaultCreateSubmission(request)` — builds a `SparkLauncher`, calls `launch()`, reads stdout/stderr in parallel threads, waits for process with timeout, parses submissionId via adapter-specific `extractSubmissionId(output)`
- `buildSparkLauncher(request)` — configures `SparkLauncher` with master, deploy mode, spark properties, main class, app resource, and app args

### SparkLauncher Execution Flow

1. `SparkAdapterBase.buildSparkLauncher()` configures the launcher (master, deploy mode, spark properties, main class, app resource, app args)
2. `launcher.launch()` starts the spark-submit process
3. Two parallel threads read stdout and stderr
4. `process.waitFor(timeoutSeconds, SECONDS)` waits for completion
5. If timed out: `process.destroyForcibly()` + `CreateErrorException`
6. If exit code 0: `extractSubmissionId(output)` parses the real Spark submission ID from output using adapter-specific regex
7. If exit code != 0: `CreateErrorException` with output

### Adapter-Specific submissionId Extraction

| Adapter | Regex | Example |
|---------|-------|---------|
| Standalone | `(driver-\d{14}-\d{4})` | `driver-20240101120000-0001` |
| YARN | `Submitted application (application_\d+_\d+) to YARN` | `application_20240101_0001` |
| Kubernetes | `pods/(spark-\S+)` (fallback: `driver-\S+`) | `spark-driver-abc` |
| Mesos | throws `CreateErrorException` (not implemented) | — |

## Schedulers

The service uses three independent schedulers running in parallel, each backed by a `ScheduledExecutorService`.

### 1. SubmissionScheduler — Task Dispatch

Polls PostgreSQL every N ms (`yarina.task.proxy4spark.scheduler.poll-interval-ms`, default `5000`) with a configurable thread pool size:

1. `claimNextTask()` — SELECT the oldest `WAITING` task with `FOR UPDATE SKIP LOCKED` (returns when no tasks)
2. Deserializes `sparkProperties` and `appArgs` from JSON columns
3. Calls `adapter.createSubmission(request)` — runs `spark-submit` via `SparkLauncher`
4. Records SparkMetrics (Counter + Timer with p50/p95/p99)
5. On success: `repository.completeTask(id, submissionId, "SUBMITTED", ...)`
6. On failure: `repository.completeTask(id, null, "ERROR", message)`

```java
ScheduledExecutorService — poolSize threads, scheduleWithFixedDelay
    ↓ claimNextTask() (FOR UPDATE SKIP LOCKED)
    ↓ adapter.createSubmission(request)  ← spark-submit process
    ↓ completeTask() / markFailed()
```

Multiple service instances can run simultaneously — database-level locking prevents duplicate claims.

### 2. ClusterStatusScheduler — Status Inspection

Polls PostgreSQL every N ms (`yarina.task.proxy4spark.inspection.poll-interval-ms`, default `10000`):

1. `claimIncompleteTasks(batchSize)` — SELECT non-terminal tasks (status NOT IN `FINISHED`, `KILLED`, `FAILED`, `ERROR`) with `FOR UPDATE SKIP LOCKED`
2. For each row with a non-null `submissionId`: calls `adapter.getSubmissionStatus(submissionId)`
3. Maps the cluster response to an external status via `ExternalStatus.fromInternal(driverState)`
4. Updates the task status in the DB: `repository.updateStatus(id, newStatus, message)`
5. On error (exception): sets status to `UNKNOWN`

This keeps the DB in sync with the actual cluster state for all non-final tasks.

### 3. CleanupScheduler — Garbage Collection

Polls PostgreSQL every N ms (`yarina.task.proxy4spark.cleanup.poll-interval-ms`, default `60000`). Each run calls `SparkProxyService.clear()` — the same method behind `POST /clear` — and logs the returned `success` flag. The scheduler no longer contains its own claim/delete logic.

`clear()` runs in one transaction:

1. `claimForCleanup(batchSize, retentionSeconds, ExternalStatus.FINAL_STATUS_NAMES)` — SELECT terminal tasks (`FINISHED`, `KILLED`, `FAILED`, `ERROR`) whose `updated_at` is older than `retentionSeconds`, with `FOR UPDATE SKIP LOCKED`, limited to `batchSize`
2. For each row: calls `adapter.clearCompleted(submissionId)`:
   - **Standalone / YARN / Mesos**: inherited default — returns success immediately (no per-submission cluster API)
   - **Kubernetes**: delegates to `killSubmission`, which finds the driver pod by submission ID and deletes it; if the pod is already gone, it returns success
3. On success: adds the ID to the delete list
4. On failure or exception: logs WARN and leaves the row for the next cycle
5. `repository.deleteAllIds(toDelete)` — bulk DELETE of the successfully cleared records

`batchSize` and `retentionSeconds` come from the `cleanup` block below and are shared by the scheduler and `POST /clear`. Cleanup never touches non-final submissions; use `/killall` for those. Exceptions are caught inside `clear()` (logged as `CleanupScheduler processBatch error`), so the scheduler keeps running and the batch is retried.

Configuration (`application.yml`):
```yaml
yarina:
  task:
    proxy4spark:
      cleanup:
        poll-interval-ms: 60000
        pool-size: 1
        batch-size: 50
        retention-seconds: 3600  # only clean records older than 1h
```

### Concurrency, locking and persistence context

- `SubmissionScheduler`, `ClusterStatusScheduler` and `CleanupScheduler` claim rows with `FOR UPDATE SKIP LOCKED`, so multiple service instances can poll concurrently without processing the same row.
- `POST /kill` locks exactly one row with `SELECT ... FOR UPDATE NOWAIT` (`findByIdLockNoWait`). If another transaction already holds the lock, PostgreSQL raises a lock error, Spring translates it to `CannotAcquireLockException`, and the service returns HTTP `200` with `success=false` and a "being processed" message instead of waiting.
- `POST /killall` loads the IDs of non-final rows through `findIdsByStatusIn(ExternalStatus.NOT_FINAL_STATUSES)`; it does not lock the whole set, every `kill()` takes its own row lock.
- Repository bulk updates and deletes use `@Modifying(clearAutomatically = true, flushAutomatically = true)`. They flush pending changes before the statement and clear the persistence context afterwards, so later reads in the same transaction do not return stale `SparkSubmission` entities.

## Metrics

The service exposes OpenMetrics (Prometheus) metrics via Spring Boot Actuator.

### Prometheus Endpoint

```
GET /actuator/prometheus
```

Enabled in `application.yml`:
```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,info,prometheus,metrics
  endpoint:
    prometheus:
      enabled: true
  metrics:
    export:
      prometheus:
        enabled: true
        step: 1m
    tags:
      application: yarina-task-proxy4spark
```

### Custom Metrics (SparkMetrics)

| Metric | Type | Tags | Description |
|--------|------|------|-------------|
| `yarina_task_proxy4spark_submission_requests_total` | Counter | `backend` | Total number of spark submission requests |
| `yarina_task_proxy4spark_submission_result_total` | Counter | `backend`, `status` (success/failed/timeout) | Total completed submissions by result |
| `yarina_task_proxy4spark_submission_duration_seconds` | Timer | `backend` | Time from spark-submit launch to submissionId capture (p50/p95/p99 histogram) |

### MetricsConfig

`MetricsConfig` configures:
1. **`MeterRegistryCustomizer`** — global naming convention that replaces dots with underscores for OpenMetrics compatibility
2. **`sparkLauncherExecutor`** — virtual thread executor for spark-submit work

## Prometheus setup

### Scraping the service

The service is scrape-ready out of the box: the Prometheus endpoint is enabled in
`application.yml` (`management.endpoint.prometheus.enabled=true`), it is served on the
application port (`server.port`, `8090` by default, `8086` on the demo stand) at
`GET /actuator/prometheus`, and `/actuator/**` is whitelisted in the security chain —
no token required.

Add a scrape job to `prometheus.yml`:

```yaml
scrape_configs:
  - job_name: yarina-task-proxy4spark
    metrics_path: /actuator/prometheus
    scrape_interval: 30s
    static_configs:
      - targets: ['yarina-task-proxy4spark:8090']
```

Verify:

```bash
curl -s http://yarina-task-proxy4spark:8090/actuator/prometheus | grep yarina_task_proxy4spark
```

Notes:

- Every metric carries the common tag `application="yarina-task-proxy4spark"`
  (`management.metrics.tags.application`) — a convenient series selector when one
  Prometheus scrapes several Yarina services.
- Besides the custom `yarina_task_proxy4spark_*` counters and timers (see
  [Metrics](#metrics)), the endpoint exposes the standard Spring Boot / JVM metrics
  (`jvm_*`, `http_server_requests_seconds`, `process_*`, `system_*`, `hikaricp_*`).
- The demo stand ships this configuration ready to use:
  `demo/compose/conf_infra/prometheus/prometheus.yml`, plus Grafana with the Prometheus
  datasource pre-provisioned (`demo/compose/conf_infra/grafana/`). Prometheus UI:
  `http://localhost:19090`, Grafana: `http://localhost:13000` (admin / admin).

### Spark job metrics are exported separately

The proxy only reports its own queue and adapter activity. The Spark applications it
launches run in separate JVMs and do **not** show up in `/actuator/prometheus`: the
`SecurityMetrics` of the credential providers (`org.yarina.security` — counters such as
`cache_hits_total` or `vault_auth_total`) are exported from the driver/executor JVMs
via the Prometheus JMX exporter javaagent. See the `yarina-credential-providers-spark`
README, section *Setting up metrics export to Prometheus*.

## Configuration

`application.yml`:

```yaml
server:
  port: 8090

spring:
  threads:
    virtual:
      enabled: true
  datasource:
    url: jdbc:postgresql://localhost:5432/postgresDB?ApplicationName=TaskProxy4Spark
    username: postgresUser
    password: postgresPW
    driver-class-name: org.postgresql.Driver
  jpa:
    hibernate:
      ddl-auto: update
    show-sql: false
    properties:
      hibernate:
        dialect: org.hibernate.dialect.PostgreSQLDialect
        format_sql: true

management:
  endpoints:
    web:
      exposure:
        include: health,info,prometheus,metrics
  endpoint:
    prometheus:
      enabled: true
  metrics:
    export:
      prometheus:
        enabled: true
        step: 1m
    tags:
      application: yarina-task-proxy4spark

yarina:
  task:
    proxy4spark:
      adapter: standalone
      spark-master: "local[*]"
      standalone:
        rest-url: "http://localhost:6066"
      yarn:
        rest-url: "http://localhost:8088"
      k8s:
        namespace: "default"
        rest-url: "http://kubernetes.default.svc"
      scheduler:
        poll-interval-ms: 5000
        pool-size: 2
      metrics:
        submission-timeout-seconds: 30
```

## Tech Stack

- Java 23
- Spring Boot (Web, Data JPA, Actuator)
- PostgreSQL
- Kubernetes Java client 27.0.0
- Spark Launcher (`spark-launcher_2.12:3.5.8`)
- Micrometer + Prometheus (`micrometer-registry-prometheus`)
- Jackson (JSON)
- Virtual Threads (Java 21+)

## Project Structure

```
yarina-task-proxy-for-spark-api/
  src/main/java/.../dto/
    CreateSubmissionRequest.java
    CreateSubmissionResponse.java
    SubmissionStatusResponse.java
    ExternalStatus.java

yarina-task-proxy-for-spark/
  src/main/java/.../
    controller/
      SparkProxyController.java
      GlobalExceptionHandler.java
    service/
      SparkProxyService.java
      SparkMetrics.java
    entity/
      SparkSubmission.java
    repository/
      SparkSubmissionRepository.java
    adapter/
      SparkAdapter.java           (interface)
      SparkAdapterBase.java       (abstract base — SparkLauncher logic)
      StandaloneSparkAdapter.java
      KubernetesSparkAdapter.java
      YarnSparkAdapter.java
      MesosSparkAdapter.java
    scheduler/
      SubmissionScheduler.java
      ClusterStatusScheduler.java
      CleanupScheduler.java
    config/
      AdapterConfig.java
      ProxyConfig.java
      MetricsConfig.java
    exception/
      CreateErrorException.java
  src/main/resources/
    application.yml
  diagrams/
    activity-*.puml
    sequence-*.puml
```

## Security

`yarina-task-proxy-for-spark` is protected with OAuth 2.0 / OIDC and uses Keycloak as the identity provider (realm `yarina`). Spring Security is configured as an **OAuth2 resource server**: every request must carry a valid JWT issued by the realm, otherwise the service returns `401`.

### Authentication

- **User requests** (UI BFF, CLI, direct API calls) - the JWT is validated via `spring.security.oauth2.resourceserver.jwt.issuer-uri`. Roles from the `realm_access.roles` claim are converted to `ROLE_<NAME>` authorities by `KeycloakRoleConverter` and can be used with `@PreAuthorize`.
- **Service-to-service calls** (`BearerTokenClientHttpRequestInterceptor`) - when a request originates from a background task (no user JWT in the `SecurityContext`), the outgoing `RestClient` obtains a `client_credentials` token through the `OAuth2AuthorizedClientManager` using the `keycloak-internal` registration (client `yarina-internal-client`) and attaches it as `Authorization: Bearer`. When a user JWT is present, it is propagated unchanged.
- Security can be switched off entirely with `yarina.security.enabled=false` (all requests become anonymous).

### Audit logging

`AuditLoggingFilter` writes one line per request to the `AUDIT_LOG` logger (file `logs/audit.log`):

```
User ID: <subject>, Username: <preferred_username>, Method: <method>, URI: <uri>, HTTP status: <status>
```

Tokens obtained with the service account are logged with the configured `yarina.security.audit.service-account-name` (default `system`) instead of the username.

### Required settings

| Property / env | Default | Description |
|---|---|---|
| `KEYCLOAK_ISSUER_URI` | `http://yarina-auth-svc:8080/realms/yarina` | Keycloak realm URL |
| `KEYCLOAK_INTERNAL_CLIENT_SECRET` | `super-secret-internal-key-987654321` | Secret of `yarina-internal-client` |
| `yarina.security.enabled` | `true` | Set `false` to disable security completely |
| `yarina.security.audit.service-account-name` | `system` | Username logged for service account tokens |
| `yarina.security.oauth2.internal-client-id` | `yarina-internal-client` | Client identifying service account tokens (`azp` claim) |
| `yarina.security.oauth2.client-registration-id` | `keycloak-internal` | OAuth2 client registration used by the interceptor |

`spring.security.oauth2.resourceserver.jwt.issuer-uri` and the `spring.security.oauth2.client` block (registration `keycloak-internal`) are preconfigured in `src/main/resources/application.yml`.

Whitelisted paths (no token required): `/healthz`, `/readyz`, `/actuator/**` (including Prometheus metrics), `/v3/api-docs/**`, `/swagger-ui/**`.

### Keycloak realm

The `yarina` realm must contain:

- **`yarina-internal-client`** - confidential client with *Service Accounts Enabled* (service-to-service calls);
- Realm roles `USER` / `ADMIN` (optional, used with `@PreAuthorize`).

The reference realm import is in `demo/compose/conf_infra/security/realms/yarina-realm.json`.
