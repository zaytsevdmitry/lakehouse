# Yarina Task Proxy for Spark

REST API прокси для запросов Spark Submit с очередью задач на PostgreSQL. Поддерживает несколько типов кластеров (Standalone, Kubernetes, YARN, MESOS) и параллельное выполнение на нескольких экземплярах сервиса.

## Обзор

Сервис выступает прокси между клиентами и кластерами Apache Spark. Он принимает запросы на отправку задач Spark через REST API (совместимый с [Spark Standalone REST API](https://spark.apache.org/docs/latest/submitting-applications.html#spark-submit-programmatic-interface)), формирует очередь в PostgreSQL, а планировщик (scheduler) отправляет их на нужный кластер через паттерн Adapter.

**Ключевые возможности:**

- REST API совместимый с форматом Spark Standalone REST API
- Очередь задач на PostgreSQL с `FOR UPDATE SKIP LOCKED` для диспетчеризации из нескольких экземпляров и `FOR UPDATE NOWAIT` для безопасного параллельного kill
- Один адаптер выбирается при старте сервиса через конфигурацию
- Паттерн Adapter для кластер-специфичных операций (kill, status, clear)
- Внешняя модель статусов по стандарту Spark REST API
- [Spark Launcher](https://mvnrepository.com/artifact/org.apache.spark/spark-launcher_2.12/3.5.8) для выполнения spark-submit
- Virtual Threads для неблокирующего выполнения spark-submit (`spring.threads.virtual.enabled=true`)
- OpenMetrics (Prometheus) метрики через `spring-boot-starter-actuator` + `micrometer-registry-prometheus`

## Архитектура

```
┌─────────────┐     ┌──────────────┐     ┌────────────┐     ┌──────────────┐
│   Client    │────▶│  Controller  │────▶│   Service  │────▶│  PostgreSQL  │
│(spark-submit)│   │  /v1/submit  │     │            │     │   (очередь)  │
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

## Модули

| Модуль | Описание |
|--------|----------|
| `yarina-task-proxy-for-spark-api` | DTO (`CreateSubmissionRequest`, `CreateSubmissionResponse`, `SubmissionStatusResponse`, `ExternalStatus`) |
| `yarina-task-proxy-for-spark` | Реализация сервиса (controller, service, adapters, scheduler, metrics) |

## API Endpoints

Базовый путь: `/v1/submissions`

| Метод | Endpoint | Описание |
|-------|----------|----------|
| `POST` | `/create` | Отправить новую задачу Spark (сохраняет в БД, возвращает `WAITING`) |
| `GET` | `/status/{submissionId}` | Получить последний сохранённый статус по proxy ID (без запроса к кластеру) |
| `POST` | `/kill/{submissionId}` | Отменить одну задачу; см. [Семантика kill и clear](#семантика-kill-и-clear) |
| `POST` | `/killall` | Остановить все задачи в незавершённом статусе |
| `POST` | `/clear` | Удалить завершённые задачи старше retention-периода; требуется `<domain>:CONTROL` |

### Модель идентификаторов

Сервис использует двойную модель ID:

- **`submissionId`** (внешний) — proxy ID (`spark_submissions.id`), возвращается клиенту во всех ответах API. Клиент использует его для запроса статуса, kill и т.д.
- **`realSubmissionId`** (внутренний) — реальный Spark driver ID (`spark_submissions.submission_id`, например `driver-abc-123`), хранится внутри и используется для общения с кластером. Парсится из stdout/stderr spark-submit через адаптер-специфичный `extractSubmissionId()` regex.

Клиент всегда работает с proxy `submissionId`. Реальный Spark submission ID разрешается внутри через слой Adapter.

## Формат запроса / ответа

### POST /create

```json
// Запрос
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

// Ответ
{
  "action": "CreateSubmissionResponse",
  "message": "WAITING",
  "submissionId": "42",
  "success": true
}
```

### GET /status/{submissionId}

`getStatus()` читает сохранённую строку из `spark_submissions` и не обращается к кластеру. `driverState` содержит последний известный внешний статус, а `message` — исходный Spark submission ID и сохранённое сообщение.

```json
// Пока в очереди
{
  "action": "StatusResponse",
  "message": "Original submissionId: null, submission message: WAITING",
  "submissionId": "42",
  "success": true,
  "driverState": "WAITING"
}

// После опроса кластера планировщиком статусов
{
  "action": "StatusResponse",
  "message": "Original submissionId: driver-20240101120000-0001, submission message: RUNNING",
  "submissionId": "42",
  "success": true,
  "driverState": "RUNNING"
}
```

Если строки нет, ответ содержит `message="NOT_FOUND"`, `success=false` и `driverState="UNKNOWN"`.

### Ответы с ошибками

`GlobalExceptionHandler` превращает исключения в `SubmissionResponse` с `action="ErrorResponse"` и `success=false`:

| Исключение | HTTP-статус | Сообщение |
|---|---|---|
| `ForbiddenException` | `403` | Текст исключения (например, отсутствует роль `CONTROL`). |
| `IllegalArgumentException` | `400` | Текст исключения (например, неверный фильтр статуса). |
| Любое другое исключение | `500` | `Internal error: <message>` |

Общее сообщение 500 — на английском и содержит текст исключения; полный стектрейс пишется в лог сервиса.

## Семантика kill и clear

### POST /kill/{submissionId}

Kill выполняется в одной транзакции и сначала блокирует строку через `SELECT ... FOR UPDATE NOWAIT` (`findByIdLockNoWait`). Результат зависит от текущего статуса:

| Текущее состояние | Действие | Ответ |
|---|---|---|
| Строки нет | — | `success=false`, `message="NOT_FOUND"` |
| Строка заблокирована другой транзакцией | — | `success=false`, `message="Submission is already being processed by another process"` (HTTP `200`) |
| `WAITING` | Статус становится `KILLED`, сообщение `Killed while waiting in queue`. Кластер не вызывается. | `success=true`, `message="KILLED"` |
| `FINISHED`, `KILLED`, `FAILED`, `ERROR` | Изменений нет. | `success=false`, `message="Submission is already in final status: <STATUS>"` |
| Незавершённый статус, но `submissionId` = `null` | Изменений нет. | `success=false`, `message="Submission has no external submissionId, cannot kill"` |
| `SUBMITTED`, `RUNNING`, `UNKNOWN` с реальным `submissionId` | Вызывается `adapter.killSubmission(submissionId)`. При успехе статус становится `KILLED`, сообщение `Killed in Spark`. | `success=true`, `message="KILLED"` |
| Адаптер сообщил об ошибке | Транзакция помечается rollback-only; строка не меняется. | `success=false`, `message="Failed to kill submission: <сообщение адаптера>"` |
| Адаптер бросил исключение | Транзакция откатывается, исключение пробрасывается. | HTTP `500` с `Internal error: <message>` |

Kill **больше не удаляет** строку. Отменённые и завершённые записи остаются в `spark_submissions`, пока [cleanup](#3-cleanupscheduler--сборка-мусора) не удалит их по истечении retention-периода. Строки `WAITING` тоже больше не удаляются — им ставится `KILLED`, чтобы сохранить историю и согласованность API статусов.

### POST /killall

`killAll()` загружает ID всех задач в незавершённом статусе (`WAITING`, `SUBMITTED`, `RUNNING`, `UNKNOWN`; `ExternalStatus.NOT_FINAL_STATUSES`) в порядке `created_at` и вызывает `kill(id)` для каждой.

- Ответ всегда `success=true` с `message="KILLED <n> tasks"`, где `<n>` — количество **выбранных** строк, а не количество успешных kill.
- Ошибки отдельных kill возвращаются самим `kill()`, но не агрегируются.
- Исключение из `kill()` (например, из адаптера) прерывает оставшийся цикл и обрабатывается как HTTP `500`.

### POST /clear

`clear()` — та же операция, которую выполняет планировщик очистки. В одной транзакции он:

1. забирает до `cleanup.batch-size` строк с завершённым статусом (`FINISHED`, `KILLED`, `FAILED`, `ERROR`), у которых `updated_at` старше `cleanup.retention-seconds`, через `FOR UPDATE SKIP LOCKED`;
2. вызывает `adapter.clearCompleted(submissionId)` для каждой строки;
3. удаляет только те строки, которые адаптер успешно очистил.

Строки, которые не удалось очистить, остаются на месте и повторяются в следующем цикле. Endpoint требует authority `<domain>:CONTROL`; иначе возвращается HTTP `403`.

Ответ имеет `action="clear"`, пустые `message`/`submissionId` и `success=true`, если транзакция закоммичена. Исключения очистки перехватываются и логируются, поэтому неудачный прогон возвращает `success=false` с HTTP `200`.

## Модель статусов

### Внешние статусы (ответы API — стандарт Spark REST API)

| Статус | Описание |
|--------|----------|
| `WAITING` | Приложение зарегистрировано на Мастере, но ожидает выделения ресурсов (воркеров/ядер) для старта. Также возвращается если планировщик не добрался до запуска или запускает в данный момент |
| `SUBMITTED` | `spark-submit` принял приложение; оно ещё не выполняется |
| `RUNNING` | Приложение запущено и выполняет задачи |
| `FINISHED` | Приложение успешно завершило работу |
| `FAILED` | Выполнение приложения завершилось аварийно |
| `KILLED` | Приложение было принудительно остановлено |
| `UNKNOWN` | Состояние приложения неизвестно |
| `ERROR` | Терминальная ошибка на стороне прокси (например, сбой `spark-submit`). Не входит в стандарт Spark REST API. |

Терминальные статусы — `FINISHED`, `KILLED`, `FAILED` и `ERROR` (`ExternalStatus.isFinalStatus`). Все остальные (`WAITING`, `SUBMITTED`, `RUNNING`, `UNKNOWN`) незавершённые: они участвуют в `/killall` и инспекции статусов.

### Внутренние статусы (база данных / планировщик)

| Статус | Описание |
|--------|----------|
| `WAITING` | Задача в очереди, ещё не забрана планировщиком |
| `SUBMITTED` | `spark-submit` успешно завершился (exit code 0); задача зарегистрирована или выполняется в кластере |
| `RUNNING` | Кластер сообщает, что приложение выполняется |
| `FINISHED` | Кластер сообщает об успехе |
| `KILLED` | Отменена через `/kill`, `/killall` или кластер сообщил `KILLED` |
| `FAILED` | `spark-submit` завершился с ошибкой или кластер сообщает о сбое |
| `ERROR` | `spark-submit` завершился ошибкой на стороне прокси или отправка не удалась |
| `UNKNOWN` | Ответ кластера не удалось сопоставить; также ставится при исключении в инспекции статусов |

### Маппинг внутренних → внешних

| Внутренний | Внешний |
|-----------|---------|
| `WAITING` | `WAITING` |
| `SUBMITTED` | `SUBMITTED` |
| `RUNNING` | `RUNNING` |
| `FINISHED` | `FINISHED` |
| `FAILED` | `FAILED` |
| `KILLED` | `KILLED` |
| `ERROR` | `ERROR` |
| `UNKNOWN` | `UNKNOWN` |

`ExternalStatus.fromInternal()` — тождественный маппинг с fallback на `UNKNOWN` для null или неизвестного значения.

### Маппинг статусов кластеров

**Kubernetes** (фаза пода → внешний статус):

| Pod Phase | Внешний статус |
|-----------|---------------|
| `Pending` | `SUBMITTED` |
| `Running` | `RUNNING` |
| `Succeeded` | `FINISHED` |
| `Failed` | `FAILED` |

**YARN** (состояние приложения → внешний статус):

| YARN State | Внешний статус |
|------------|---------------|
| `NEW`, `NEW_SAVING`, `SUBMITTED`, `ACCEPTED` | `SUBMITTED` |
| `RUNNING` | `RUNNING` |
| `FINISHED` | `FINISHED` |
| `FAILED` | `FAILED` |
| `KILLED` | `KILLED` |

**Standalone** — маппинг через `fromStandaloneState()` (состояние driver из Spark Master REST API):

| Состояние driver | Внешний статус |
|-------------------|---------------|
| `SUBMITTED`, `RELAUNCHING` | `SUBMITTED` |
| `RUNNING` | `RUNNING` |
| `FINISHED` | `FINISHED` |
| `FAILED`, `ERROR` | `FAILED` |
| `KILLED` | `KILLED` |
| любое другое | `UNKNOWN` |

## Выбор адаптера

Адаптер выбирается при старте сервиса через `yarina.task.proxy4spark.adapter`:

| Значение | Адаптер |
|----------|---------|
| `standalone` | `StandaloneSparkAdapter` |
| `k8s` / `kubernetes` | `KubernetesSparkAdapter` |
| `yarn` | `YarnSparkAdapter` |
| `mesos` | `MesosSparkAdapter` |

## Адаптеры

| Адаптер | Реализация | API кластера | Конфигурация URL |
|---------|-----------|--------------|------------------|
| `StandaloneSparkAdapter` | SparkLauncher + REST (RestClient) | Spark Master REST API | `yarina.task.proxy4spark.standalone.rest-url` |
| `KubernetesSparkAdapter` | SparkLauncher + Kubernetes Java client 27.0.0 | K8s API (pods) | `yarina.task.proxy4spark.k8s.rest-url` |
| `YarnSparkAdapter` | SparkLauncher + REST (RestClient) | YARN ResourceManager REST API | `yarina.task.proxy4spark.yarn.rest-url` |
| `MesosSparkAdapter` | Заглушка (не реализован) | — | — |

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

Массовый kill больше не является операцией адаптера. `SparkProxyService.killAll()` выбирает ID незавершённых задач и вызывает `kill(id)` для каждой, поэтому адаптеру нужен только kill одной задачи. `postClear()` — no-op hook по умолчанию (Standalone отправляет запрос в реальный `/v1/submissions/clear`); текущий путь `clear()` его не вызывает.

Поведение kill и clear по адаптерам:

| Адаптер | `killSubmission` | `clearCompleted` |
|---|---|---|
| Standalone | `POST /v1/submissions/kill/{submissionId}`; сетевая/API-ошибка → `success=false`. | Унаследованный default: сразу возвращает `success=true`. |
| YARN | Ищет приложение, затем `DELETE /ws/v1/cluster/apps/{id}`; приложение не найдено или ошибка → `success=false`. | Унаследованный default: `success=true`. |
| Kubernetes | Находит pod драйвера по submission ID и удаляет его; если pod уже исчез → `success=true`; ошибка API → `success=false`. | Делегирует в `killSubmission`, поэтому отсутствующий pod тоже считается успехом. |
| Mesos | Не реализован → `success=false`. | Унаследованный default: `success=true`. |

Все адаптеры наследуют `SparkAdapterBase`, который предоставляет:
- `defaultCreateSubmission(request)` — создаёт `SparkLauncher`, вызывает `launch()`, параллельно читает stdout/stderr, ждёт завершения процесса с таймаутом, парсит submissionId через адаптер-специфичный `extractSubmissionId(output)`
- `buildSparkLauncher(request)` — конфигурирует `SparkLauncher` (master, deploy mode, spark properties, main class, app resource, app args)

### SparkLauncher Execution Flow

1. `SparkAdapterBase.buildSparkLauncher()` конфигурирует лаунчер (master, deploy mode, spark properties, main class, app resource, app args)
2. `launcher.launch()` запускает процесс spark-submit
3. Два параллельных потока читают stdout и stderr
4. `process.waitFor(timeoutSeconds, SECONDS)` ждёт завершения
5. При таймауте: `process.destroyForcibly()` + `CreateErrorException`
6. При exit code 0: `extractSubmissionId(output)` парсит реальный Spark submission ID из вывода через адаптер-специфичный regex
7. При exit code != 0: `CreateErrorException` с выводом

### Адаптер-специфичный извлечение submissionId

| Адаптер | Regex | Пример |
|---------|-------|--------|
| Standalone | `(driver-\d{14}-\d{4})` | `driver-20240101120000-0001` |
| YARN | `Submitted application (application_\d+_\d+) to YARN` | `application_20240101_0001` |
| Kubernetes | `pods/(spark-\S+)` (fallback: `driver-\S+`) | `spark-driver-abc` |
| Mesos | бросает `CreateErrorException` (не реализовано) | — |

## Планировщики

Сервис использует три независимых планировщика, работающих параллельно. Каждый запущен на `ScheduledExecutorService`.

### 1. SubmissionScheduler — Диспетчеризация задач

Опрашивает PostgreSQL каждые N мс (`yarina.task.proxy4spark.scheduler.poll-interval-ms`, по умолчанию `5000`) с настраиваемым пулом потоков:

1. `claimNextTask()` — SELECT самой старой `WAITING` задачи с `FOR UPDATE SKIP LOCKED` (возвращает null если задач нет)
2. Десериализует `sparkProperties` и `appArgs` из JSON-колонок
3. Вызывает `adapter.createSubmission(request)` — запускает `spark-submit` через `SparkLauncher`
4. Записывает SparkMetrics (Counter + Timer с p50/p95/p99)
5. При успехе: `repository.completeTask(id, submissionId, "SUBMITTED", ...)`
6. При ошибке: `repository.completeTask(id, null, "ERROR", message)`

```java
ScheduledExecutorService — poolSize потоков, scheduleWithFixedDelay
    ↓ claimNextTask() (FOR UPDATE SKIP LOCKED)
    ↓ adapter.createSubmission(request)  ← процесс spark-submit
    ↓ completeTask() / markFailed()
```

Несколько экземпляров сервиса могут работать одновременно — блокировка на уровне БД предотвращает повторное взятие задачи.

### 2. ClusterStatusScheduler — Инспекция статусов

Опрашивает PostgreSQL каждые N мс (`yarina.task.proxy4spark.inspection.poll-interval-ms`, по умолчанию `10000`):

1. `claimIncompleteTasks(batchSize)` — SELECT незавершённых задач (status NOT IN `FINISHED`, `KILLED`, `FAILED`, `ERROR`) с `FOR UPDATE SKIP LOCKED`
2. Для каждой строки с непустым `submissionId`: вызывает `adapter.getSubmissionStatus(submissionId)`
3. Маппит ответ кластера во внешний статус через `ExternalStatus.fromInternal(driverState)`
4. Обновляет статус задачи в БД: `repository.updateStatus(id, newStatus, message)`
5. При ошибке (exception): устанавливает статус `UNKNOWN`

Это держит БД синхронизированной с реальным состоянием кластера для всех незавершённых задач.

### 3. CleanupScheduler — Сборка мусора

Опрашивает PostgreSQL каждые N мс (`yarina.task.proxy4spark.cleanup.poll-interval-ms`, по умолчанию `60000`). Каждый прогон вызывает `SparkProxyService.clear()` — тот же метод, что стоит за `POST /clear`, — и логирует возвращённый флаг `success`. Собственной логики claim/delete у планировщика больше нет.

`clear()` выполняется в одной транзакции:

1. `claimForCleanup(batchSize, retentionSeconds, ExternalStatus.FINAL_STATUS_NAMES)` — SELECT завершённых задач (`FINISHED`, `KILLED`, `FAILED`, `ERROR`), чей `updated_at` старше `retentionSeconds`, с `FOR UPDATE SKIP LOCKED`, не более `batchSize` строк
2. Для каждой строки: вызывает `adapter.clearCompleted(submissionId)`:
   - **Standalone / YARN / Mesos**: унаследованный default — сразу возвращает успех (нет кластерного API на одну задачу)
   - **Kubernetes**: делегирует в `killSubmission`, который находит pod драйвера по submission ID и удаляет его; если pod уже исчез — возвращает успех
3. При успехе: ID добавляется в список на удаление
4. При неудаче или исключении: пишется WARN, строка остаётся на следующий цикл
5. `repository.deleteAllIds(toDelete)` — bulk DELETE успешно очищенных записей

`batchSize` и `retentionSeconds` берутся из блока `cleanup` ниже и используются и планировщиком, и `POST /clear`. Cleanup не трогает незавершённые задачи — для них есть `/killall`. Исключения перехватываются внутри `clear()` (лог `CleanupScheduler processBatch error`), поэтому планировщик продолжает работу, а батч повторяется.

Конфигурация (`application.yml`):
```yaml
yarina:
  task:
    proxy4spark:
      cleanup:
        poll-interval-ms: 60000
        pool-size: 1
        batch-size: 50
        retention-seconds: 3600  # только записи старше 1ч
```

### Конкурентность, блокировки и persistence context

- `SubmissionScheduler`, `ClusterStatusScheduler` и `CleanupScheduler` забирают строки через `FOR UPDATE SKIP LOCKED`, поэтому несколько экземпляров сервиса могут опрашивать БД параллельно и не обрабатывать одну и ту же строку.
- `POST /kill` блокирует ровно одну строку через `SELECT ... FOR UPDATE NOWAIT` (`findByIdLockNoWait`). Если блокировку уже держит другая транзакция, PostgreSQL возвращает ошибку блокировки, Spring преобразует её в `CannotAcquireLockException`, и сервис отвечает HTTP `200` с `success=false` и сообщением «being processed» вместо ожидания.
- `POST /killall` получает ID незавершённых строк через `findIdsByStatusIn(ExternalStatus.NOT_FINAL_STATUSES)`; весь набор не блокируется, каждый `kill()` берёт блокировку своей строки.
- Bulk-обновления и удаления в репозитории помечены `@Modifying(clearAutomatically = true, flushAutomatically = true)`. Они сбрасывают накопленные изменения перед запросом и очищают persistence context после, поэтому последующие чтения в той же транзакции не возвращают устаревшие сущности `SparkSubmission`.

## Метрики

Сервис предоставляет OpenMetrics (Prometheus) метрики через Spring Boot Actuator.

### Prometheus Endpoint

```
GET /actuator/prometheus
```

Включается в `application.yml`:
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

### Пользовательские метрики (SparkMetrics)

| Метрика | Тип | Теги | Описание |
|---------|-----|------|----------|
| `yarina_task_proxy4spark_submission_requests_total` | Counter | `backend` | Общее количество запросов на отправку spark |
| `yarina_task_proxy4spark_submission_result_total` | Counter | `backend`, `status` (success/failed/timeout) | Завершённые отправки по результату |
| `yarina_task_proxy4spark_submission_duration_seconds` | Timer | `backend` | Время от запуска spark-submit до захвата submissionId (p50/p95/p99 гистограмма) |

### MetricsConfig

`MetricsConfig` конфигурирует:
1. **`MeterRegistryCustomizer`** — глобальная конвенция именования, заменяющая точки на подчёркивания для совместимости с OpenMetrics
2. **`sparkLauncherExecutor`** — virtual thread executor для работы spark-submit

## Настройка Prometheus

### Сбор метрик сервиса

Сервис готов к scrape «из коробки»: Prometheus-endpoint включён в `application.yml`
(`management.endpoint.prometheus.enabled=true`), отдаётся на порту приложения
(`server.port`, по умолчанию `8090`, на демо-стенде `8086`) по пути
`GET /actuator/prometheus`, а `/actuator/**` находится в белом списке security-цепочки —
токен не нужен.

Добавьте scrape-задачу в `prometheus.yml`:

```yaml
scrape_configs:
  - job_name: yarina-task-proxy4spark
    metrics_path: /actuator/prometheus
    scrape_interval: 30s
    static_configs:
      - targets: ['yarina-task-proxy4spark:8090']
```

Проверка:

```bash
curl -s http://yarina-task-proxy4spark:8090/actuator/prometheus | grep yarina_task_proxy4spark
```

Замечания:

- Каждая метрика несёт общий тег `application="yarina-task-proxy4spark"`
  (`management.metrics.tags.application`) — удобный селектор серий, когда один
  Prometheus собирает метрики сразу с нескольких сервисов Yarina.
- Помимо собственных counter/timer `yarina_task_proxy4spark_*` (см. [Метрики](#метрики)),
  endpoint отдаёт стандартные метрики Spring Boot / JVM (`jvm_*`,
  `http_server_requests_seconds`, `process_*`, `system_*`, `hikaricp_*`).
- Демо-стенд содержит эту конфигурацию в готовом виде:
  `demo/compose/conf_infra/prometheus/prometheus.yml`, плюс Grafana с преднастроенным
  источником данных Prometheus (`demo/compose/conf_infra/grafana/`). UI Prometheus:
  `http://localhost:19090`, Grafana: `http://localhost:13000` (admin / admin).

### Метрики Spark-задач экспортируются отдельно

Прокси отчитывается только о собственной очереди и адаптерах. Запускаемые им
Spark-приложения живут в отдельных JVM и в `/actuator/prometheus` **не** попадают:
`SecurityMetrics` провайдеров секретов (`org.yarina.security` — счётчики вида
`cache_hits_total`, `vault_auth_total`) экспортируются из JVM driver/executor через
javaagent Prometheus JMX exporter — см. README `yarina-credential-providers-spark`,
раздел «Настройка передачи метрик в Prometheus».

## Конфигурация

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

## Технологический стек

- Java 23
- Spring Boot (Web, Data JPA, Actuator)
- PostgreSQL
- Kubernetes Java client 27.0.0
- Spark Launcher (`spark-launcher_2.12:3.5.8`)
- Micrometer + Prometheus (`micrometer-registry-prometheus`)
- Jackson (JSON)
- Virtual Threads (Java 21+)

## Структура проекта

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
      SparkAdapter.java           (интерфейс)
      SparkAdapterBase.java       (абстрактный базовый — логика SparkLauncher)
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

## Безопасность

`yarina-task-proxy-for-spark` защищен по OAuth 2.0 / OIDC с Keycloak в качестве identity provider (realm `yarina`). Spring Security настроен как **OAuth2 resource server**: каждый запрос должен содержать валидный JWT, выпущенный этим realm, иначе сервис возвращает `401`.

### Аутентификация

- **Запросы пользователей** (UI BFF, CLI, прямые вызовы API) - JWT проверяется по `spring.security.oauth2.resourceserver.jwt.issuer-uri`. Роли из claim'а `realm_access.roles` конвертируются в authorities `ROLE_<ИМЯ>` классом `KeycloakRoleConverter` и могут использоваться в `@PreAuthorize`.
- **Межсервисные вызовы** (`BearerTokenClientHttpRequestInterceptor`) - если запрос инициирован фоновой задачей (в `SecurityContext` нет пользовательского JWT), исходящий `RestClient` получает токен `client_credentials` через `OAuth2AuthorizedClientManager` по регистрации `keycloak-internal` (клиент `yarina-internal-client`) и добавляет его как `Authorization: Bearer`. При наличии пользовательского JWT он пробрасывается без изменений.
- Безопасность можно полностью отключить свойством `yarina.security.enabled=false` (все запросы становятся анонимными).

### Аудит

`AuditLoggingFilter` пишет одну строку на каждый запрос в логгер `AUDIT_LOG` (файл `logs/audit.log`):

```
User ID: <subject>, Username: <preferred_username>, Method: <method>, URI: <uri>, HTTP status: <status>
```

Для токенов, полученных через service account, вместо имени пользователя подставляется значение `yarina.security.audit.service-account-name` (по умолчанию `system`).

### Необходимые настройки

| Свойство / env | По умолчанию | Описание |
|---|---|---|
| `KEYCLOAK_ISSUER_URI` | `http://yarina-auth-svc:8080/realms/yarina` | URL realm'а Keycloak |
| `KEYCLOAK_INTERNAL_CLIENT_SECRET` | `super-secret-internal-key-987654321` | Секрет клиента `yarina-internal-client` |
| `yarina.security.enabled` | `true` | `false` полностью отключает безопасность |
| `yarina.security.audit.service-account-name` | `system` | Имя пользователя в аудите для service account токенов |
| `yarina.security.oauth2.internal-client-id` | `yarina-internal-client` | Клиент, идентифицирующий service account токены (claim `azp`) |
| `yarina.security.oauth2.client-registration-id` | `keycloak-internal` | OAuth2-регистрация, используемая интерцептором |

`spring.security.oauth2.resourceserver.jwt.issuer-uri` и блок `spring.security.oauth2.client` (регистрация `keycloak-internal`) преднастроены в `src/main/resources/application.yml`.

Пути из белого списка (токен не требуется): `/healthz`, `/readyz`, `/actuator/**` (включая метрики Prometheus), `/v3/api-docs/**`, `/swagger-ui/**`.

### Realm Keycloak

В realm `yarina` должны быть:

- **`yarina-internal-client`** - confidential-клиент с включенными *Service Accounts* (межсервисные вызовы);
- роли realm'а `USER` / `ADMIN` (опционально, используются в `@PreAuthorize`).

Эталонный realm для импорта: `demo/compose/conf_infra/security/realms/yarina-realm.json`.
