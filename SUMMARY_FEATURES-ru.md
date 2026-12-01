# Реестр функциональных возможностей проекта (на основе документации)

Реестр составлен по Markdown-документам репозитория (за исключением зеркал `doc-ru/`, `node_modules/` и чисто сборочных инструкций). Отражает состояние после tag **1.1.1** (включая изменения 1.2.0 / Unreleased).

Структура:
- **Общеплатформенные** разделы описывают сквозные концепции, документированные в корневых `doc/` и `doc-ru/`.
- **Модули** соответствуют только подпроектам репозитория из списка ниже. Деление внутри модуля не используется.

---

## Общеплатформенное: платформа Yarina (metadata-driven управление данными)
*Исходные файлы: `./README.md`, `./README_ru.md`, `./CHANGELOG.md`, `./doc/system_design/system_design.md`*

- **Metadata-driven ETL/ELT-конвейеры**: универсальный конвейер вместо кода под каждый источник — структуры данных и правила трансформаций меняются внешними конфигурациями (SQL/JSON) без переписывания кода.
- **Единый источник истины по метаданным**: централизованные метаданные (datasources, datasets, schedules, scenarios, quality metrics) обеспечивают data lineage, контроль доступа и комплаенс.
- **Интеллектуальная автоматизация**: метаданные запускают автоматические трансформации и событийно-ориентированные процессы.
- **Состав сервисов**: config-svc, scheduler-svc, task-executor-svc, state-svc, Spark-приложения (dataset/DQ), UI, CLI, task-proxy-for-spark, безопасность (Keycloak, OpenBao), деплой Docker/K8s.
- **Полный цикл «конфигурация → задача»**: публикация изменений → построение задачи → очередь → блокировка → LOCKED → выполнение → SUCCESS → heartbeat/release.
- **Открытый вопрос**: осиротевший lock при удалении расписания (`./doc-ru/questions.md`).

## Общеплатформенное: модель сущностей
*Исходные файлы: `./doc/entities_design/entities_design.md`*

- **Базовые сущности**: NameSpace, DataSource/DataSourceSvcItem/Driver, DataSet (schema/table/endPoint, columnSchema, constraints, sources, properties, partitionStmt), SQLTemplate, Schedule, TemplateScenarioAct/TemplateTask/TemplateTaskEdge, ScenarioAct/ScenarioActTask/ScenarioActEdge, TaskExecutionServiceGroup, Script/ScriptReference, QualityMetricsConf.
- **Логические зависимости**: script → dataset/sqlTemplate/quality-metric; scenarioActTemplate → schedule; taskExecutionService → scenarioActTemplate; dataset → schedule/quality-metric; dataSource → dataset; sqlTemplate → driver/datasource/dataset.
- **Доменная модель**: конфигурационный домен — единица изоляции; конструкты, загруженные из домена, получают `domainKeyName` как атрибут владения, при этом `keyName` остаётся глобальным первичным ключом. Домен не пишется в YAML и выводится из раскладки репозитория.

## Общеплатформенное: домены и репозитории
*Исходные файлы: `./yarina-domain-api/doc-ru/readme.md`, `./yarina-config-svc/doc/content_configuration/domains.md`, `./yarina-ui-svc/doc/readme.md`, `./yarina-scheduler-svc/doc/readme.md`, `./yarina-task-executor-svc/doc/readme.md`*

- **Домен = единица изоляции = Git-репозиторий**: каждый домен владеет репозиторием, забирается/применяется независимо; `domainKeyName` проставляется загруженным конструктам и всегда побеждает значение из DTO.
- **Дерево доменов**: вложенные домены в `yarina.domains.<name>.domains`, обход в глубину; родитель раньше детей; `priority` по возрастанию, отсутствие priority — в конец; вложенность влияет на распространение отказа, не на хранение.
- **Глобальный `keyName`**: первичный ключ остаётся глобальным; один и тот же `keyName` не может существовать в двух доменах.
- **Правила изоляции**: Schedule может ссылаться только на датасеты своего домена; REST не может перезаписать конструкт одного домена конструктом другого (`DomainConflictException` → 409); удаление файла из репозитория снимает `isVcsManaged`, но не удаляет конструкт. `SQLTemplate` не штампуется доменом; домен выводится из ссылающихся Driver/Task.
- **Поведение по сервисам**: config-svc синхронизирует домены из Git; ui-svc создаёт workspace/review по доменам; scheduler-svc отклоняет публикацию, если домен расписания не разрешён группой исполнения (`CONF_ERROR`, в Kafka не публикуется); task-executor-svc применяет per-domain/per-datasource `service-properties` при исполнении.

## Общеплатформенное: безопасность
*Исходные файлы: `./doc/security/security.md`*

- **Единый IdP (Keycloak)**: realm `yarina`, OAuth2/OIDC/JWT; доменные роли `<domain>:VIEWER`/`EDITOR`/`CONTROL` и глобальная `WORKSPACE_ADMIN`; UI и internal service клиенты.
- **Безопасность сервис-к-сервису**: backend-сервисы как OAuth2 Resource Server (проверка JWKS), ретрансляция пользовательского JWT или `client_credentials` для фоновых обработок; whitelist для health/actuator/OpenAPI; безопасность можно отключить.
- **UI/BFF**: authorization code flow, HTTP-сессия (JSESSIONID), CSRF (XSRF-TOKEN).
- **Авторизация Spark-приложений**: драйверы аутентифицируются по `client_credentials` для callback; секреты/токены не передаются аргументами задач; маскирование секретов в логах Spark.
- **Секреты подключений**: пароли БД и ключи S3 резолвятся в рантайме из OpenBao/Vault или Yandex Cloud Lockbox; безопасный `JDBCTableCatalog`; TTL-кэш 5 мин; обратная совместимость.
- **Аудит**: `AuditLoggingFilter` пишет структурированную JSON-запись на каждый запрос (User ID, Username, Method, URI, статус); service accounts логируются как `system`, действия пользователя через BFF — под реальным Keycloak-username.

---

## Модули

## Модуль: yarina-airflow-integration
*Исходные файлы: `./yarina-airflow-integration/README.md`, `./yarina-airflow-integration/doc/installation.md`, `./yarina-airflow-integration/doc/configuration.md`*

- **Две интеграции**: жизненный цикл интервальных состояний (`check dependencies → LOCK → ETL → SUCCESS/unlock`) и асинхронная отправка Spark через `yarina-task-proxy-for-spark` (`create → poll status → FINISHED`).
- **Раздельные деревья плагинов Airflow 2.x / 3.x**: код намеренно дублирован; в `$AIRFLOW_HOME/plugins` копируется ровно один вариант; внешняя зависимость — `apache-airflow-providers-http`.
- **Hooks**: `YarinaBaseHook` (OAuth2 `client_credentials`, JSON-заголовки, таймауты, sanitization extras, единая обработка HTTP-ошибок), `YarinaStateHook`, `YarinaConfigHook`, `YarinaSparkProxyHook`.
- **Operators**: `YarinaStateCheckOperator` (семантика 1:1 с `DependencyCheckStateTaskProcessor`), `YarinaStateLockOperator`/`YarinaStateUnlockOperator` (включая `force_unlock`), `YarinaSparkSubmitOperator` (XCom `spark_submission_id`, опрос до `FINISHED`, fail на `FAILED`/`KILLED`/timeout).
- **Поставка**: дефолтные connections/Keycloak realm, DAG-шаблоны для обеих мажорных версий Airflow, unit/lifecycle-тесты с in-memory state-svc эмулятором, EN/RU docs, CI workflow, сервис в demo compose. Spark-оператор не вызывает `/kill`, `/killall`, `/clear`.

## Модуль: yarina-cli
*Исходные файлы: `./yarina-cli/doc/commandline.MD`*

- **Интерактивный CLI-клиент** для управления метаданными Yarina через `yarina-config-rest-client` и операциями scheduler через `yarina-scheduler-rest-client`.
- **Spring Boot non-web режим** с настраиваемыми URL config/scheduler сервисов.
- **Интерактивный формат команд**: команды вводятся с разделителем `/`; поддерживает операции управления сервисами/метаданными, предоставляемые CLI.

## Модуль: yarina-common
*Исходные файлы: Maven-модуль `yarina-common`*

- **Общая библиотека**: DTO, константы, базовые модели/утилиты и контракты, переиспользуемые сервисами и клиентами Yarina.

## Модуль: yarina-common-health
*Исходные файлы: Maven-модуль `yarina-common-health`*

- **Общие health-утилиты**: компоненты health-check/readiness/liveness и интеграции статусов сервисов.

## Модуль: yarina-common-rest-client
*Исходные файлы: Maven-модуль `yarina-common-rest-client`*

- **Базовая инфраструктура REST-клиентов**: общая HTTP/REST поддержка, конфигурация и обработка ошибок для REST-клиентских модулей Yarina.

## Модуль: yarina-common-test
*Исходные файлы: Maven-модуль `yarina-common-test`*

- **Общие тестовые утилиты**: фикстуры/хелперы для unit/integration тестов модулей Yarina.

## Модуль: yarina-config-rest-client
*Исходные файлы: Maven-модуль `yarina-config-rest-client`*

- **REST-клиент config-svc**: Java-клиент API `yarina-config-svc`, используется CLI, scheduler, task executor, UI и интеграциями.

## Модуль: yarina-config-svc
*Исходные файлы: `./yarina-config-svc/doc/readme.md`, `./yarina-config-svc/doc/content_configuration/*.md`, `./yarina-config-svc/doc/vcs/vcs_for_developers.md`*

- **Единый источник истины метаданных**: CRUD-хранилище в PostgreSQL (`yarina_config`) с REST API `/v1_0/configs`; используется scheduler-svc, task-executor-svc, state-svc.
- **Публикация конфигураций**: transaction outbox в Kafka `configuration_changes` (`ConfigurationChangeDTO`, SAVE/DELETE, первоначальная рассылка при старте).
- **Составные/effective endpoints**: effective-конфигурация расписания, конфигурация задачи, сборка скриптов модели датасета, срез sources, составные объекты по ключу.
- **Управление моделью метаданных**: NameSpace, Driver (шаблоны SQL-диалекта), DataSource, DataSet (фрагменты модели, columnSchema, constraints, sources, properties, partitionStmt), data lineage, Quality metric, Scenario act template, Schedule, Scripts/script references/collections, SQL template, Task executor service group, Task.
- **VCS/GitOps**: Git как source of truth, Kubernetes-style YAML/JSON, периодический pull/diff/sync в одной транзакции; `VcsClient`/`GitVcsClient` (JGit), `GitOpsYamlParser` + `ConfigurationProduceResolver` SPI; владение `isVcsManaged`, REST 409 для управляемых конструктов, unmanage при удалении файла; read-only REST для VCS logs/object logs.
- **Доменная синхронизация**: домены из `yarina-domain-api`, per-domain Git репозитории/учётные данные, проставление `domainKeyName`, проверки изоляции, 409 при конфликте доменов.
- **Безопасность и аудит**: Keycloak OAuth2/JWT resource server, `client_credentials`, `AuditLoggingFilter`, health `/healthz`/`/readyz`.

## Модуль: yarina-credential-providers-jdbc
*Исходные файлы: `./yarina-credential-providers-jdbc/pom.xml`, `./doc/security/security.md`*

- **Лёгкие JDBC secret-провайдеры** для OpenBao/Vault и Yandex Cloud Lockbox, общие для Spark credential provider и сервисов Yarina; без зависимости на Spring.
- **Контракт runtime-разрешения секретов** для JDBC-подключений, включая использование в `JdbcConnectionFactory` вне Spark.

## Модуль: yarina-credential-providers-spark
*Исходные файлы: `./yarina-credential-providers-spark/doc/README.md`, `./doc/security/security.md`*

- **Динамические секреты в рантайме для Spark 3.5.x** на Driver и Executors без Spring: пароли JDBC и S3-ключи вместо хардкода в конфиге.
- **Провайдеры**: OpenBao/HashiCorp Vault (`VAULT_TOKEN` или Kubernetes ServiceAccount JWT) и Yandex Cloud Lockbox (Instance Metadata или файл authorized key).
- **Безопасная интеграция со Spark**: `YarinaSecureJDBCTableCatalog` вырезает security-опции перед базовым каталогом; S3A-провайдеры `BaoS3CredentialsProvider`, `YcLockboxS3CredentialsProvider`; in-memory TTL-кэш 5 мин; `YarinaSecurityContext` для distributed closures; redaction логов.

## Модуль: yarina-domain-api
*Исходные файлы: `./yarina-domain-api/doc-ru/readme.md`*

- **Общая модель доменов**: пространство имён `yarina.domains.<name>`, `DomainSettings`, `GitProperties`, `GitCredentialsSettings`; нормализация имён, ошибка коллизии регистра на старте, обход дерева (`rootDomains`/`nestedDomains`/`orderedDomains`).
- **Per-domain Git-доступ**: `DomainVcsSpec`, `DomainVcsFactory`, `VcsClient` SPI с `GitVcsClient` (JGit); `clientFor` для постоянных read-клонов, `repositoryFor` для транзиентных клонов/review; учётные данные по доменам, без merge/глобального аккаунта.
- **Раскладка репозитория (`DomainLayout`)**: поддержка плоских single-domain репозиториев и multi-domain контейнеров `domains/<name>/`; позитивное определение контейнера защищает от ошибочного скоупинга плоских репозиториев с бизнес-папкой `domains/`; единое правило для snapshot scoping и review expansion.

## Модуль: yarina-jinjava
*Исходные файлы: Maven-модуль `yarina-jinjava`*

- **Поддержка шаблонизации Jinjava**: общие утилиты/расширения шаблонизации для сервисов Yarina (SQL/скрипты/конфигурации, границы интервалов, `refCat`, динамические фрагменты).

## Модуль: yarina-scheduler-rest-client
*Исходные файлы: Maven-модуль `yarina-scheduler-rest-client`*

- **REST-клиент scheduler-svc**: Java-клиент API `yarina-scheduler-svc`, используется UI/CLI/интеграциями для расписаний, задач, lock и управляющих операций.

## Модуль: yarina-scheduler-svc
*Исходные файлы: `./yarina-scheduler-svc/doc/readme.md`, `./yarina-scheduler-svc/doc/scheduling/Scheduling.md`, `./yarina-scheduler-svc/doc/restapi.md`*

- **Регистрация и жизненный цикл расписаний**: потребляет `configuration_changes` (Schedule SAVE), строит экземпляры по `intervalExpression`; статусы NEW → RUNNING → SUCCESS/FAILED; `enabled` управляет созданием/обработкой.
- **Оркестрация сценариев/задач**: создаёт экземпляры сценариев/задач, трекает статусы, параметризует интервалы Jinjava, разрешает зависимости через `scenarioActEdges` и `dagEdges`.
- **Очередь, locks, retries**: публикует задачи в Kafka `scheduled_task_msg`; протокол lock/heartbeat/release; автоматические ретраи с задержками/лимитами.
- **Доменная проверка при публикации**: домен расписания сверяется с `allowedDomains ∪ {domainKeyName}` группы исполнения; несовпадение даёт `CONF_ERROR` и не публикует в Kafka.
- **REST API, безопасность, аудит**: endpoints расписаний/задач/lock, `SchedulerRestClientApi`, Keycloak OAuth2/JWT, `client_credentials`, аудит-логирование.

## Модуль: yarina-spark-kafka-catalog
*Исходные файлы: `./yarina-spark-kafka-catalog/doc/README.md`*

- **Kafka как каталог Spark DataSource V2**: топики Kafka представлены как Spark-таблицы; имя таблицы — `DataSetDTO.keyName`, физический топик — `DataSetDTO.tableName` (или fallback на keyName); каталог read/write only.
- **Схема/подключение из метаданных Yarina**: схема из `DataSetDTO.columnSchema`, подключение из Kafka `DataSourceDTO` (`service.host/port` или `bootstrap.servers`, `service.properties`).
- **Чтение**: batch и micro-batch streaming через Kafka client API; `startingOffsets`/`endingOffsets`, `maxOffsetsPerTrigger`; batch broker time index `startingTimestamp`/`endingTimestamp`, разрешение `[start, end)` через `KafkaConsumer.offsetsForTimes`.
- **Запись**: V2 append/streaming write, JSON-значения, опциональный `key.column`, `value.format=json`, override `topic`, producer-опции, `ACCEPT_ANY_SCHEMA`.
- **Синтетические брокерные колонки**: read-only `timestamp`, `offset`, `valueSize`; не парсятся из JSON, исключаются при записи, защищены от коллизий.
- **Секреты, кэширование, конфигурация**: `SecretProvider` резолвит JAAS-пароль только при создании клиента; provider-ключи маскируются; кэши таблиц/схем с TTL/invalidation; внедрение `ConfigRestClientApi` или reflection-опция.

## Модуль: yarina-spark-rest-client
*Исходные файлы: Maven-модуль `yarina-spark-rest-client`*

- **Spark REST-клиент**: Java-клиентские утилиты для взаимодействия со Spark REST endpoints, используемые компонентами Spark-интеграции Yarina.

## Модуль: yarina-state-rest-client
*Исходные файлы: Maven-модуль `yarina-state-rest-client`*

- **REST-клиент state-svc**: Java-клиент API `yarina-state-svc`, используется scheduler/task executor/UI/интеграциями.

## Модуль: yarina-state-svc
*Исходные файлы: `./yarina-state-svc/doc/readme.md`, `./yarina-state-svc/doc/restapi.md`*

- **Хранение состояний интервалов датасетов**: хранит интервалы LOCKED/SUCCESS, покрывающие временной ряд датасета.
- **Защита от конфликтов**: отклоняет запись, если `lockSource` не совпадает с записанным незакрытым интервалом (`LockedStateRuntimeException`).
- **Поиск пробелов**: возвращает интервалы без SUCCESS в заданном окне; при отсутствии состояний возвращает весь запрошенный интервал.
- **Компактная запись**: пересекающиеся интервалы сжимаются/разбиваются при записи; дубликаты исключаются уникальным ограничением.
- **REST API, безопасность, аудит**: endpoints `/wrong`, PUT/GET dataset state, `StateRestClientApi`, Keycloak OAuth2/JWT, `client_credentials`, аудит-логирование.

## Модуль: yarina-task-executor-api
*Исходные файлы: Maven-модуль `yarina-task-executor-api`*

- **Контракты исполнения задач**: интерфейс `TaskProcessor`, абстракции task body, абстракции источников данных, SQLTemplate resolver и общие контракты для executor-сервиса и Spark-приложений.

## Модуль: yarina-task-executor-rest-client
*Исходные файлы: Maven-модуль `yarina-task-executor-rest-client`*

- **REST-клиент task-executor**: Java-клиент для management/control endpoints task-executor.

## Модуль: yarina-task-executor-spark-api
*Исходные файлы: `./yarina-task-executor-spark-api/doc/readme.md`*

- **Контракты Spark-исполнения задач**: API/контракты для Spark task bodies и интеграции исполнения, отделяющие распределённую логику от конкретных реализаций процессоров.

## Модуль: yarina-task-executor-spark-dataset-app
*Исходные файлы: `./yarina-task-executor-spark-dataset-app/doc/kafka-processor-bodies.md`*

- **Spark dataset-приложение**: выполняет логику ProcessBody на стороне Spark-кластера; BodyStarter выбирает/конфигурирует нужный ProcessBody.
- **Чтение/запись Kafka через каталог**: доступ к топикам Kafka через `yarina-spark-kafka-catalog` (`spark.sql.catalog.<DataSourceDTO.keyName>`); секреты резолвятся каталогом через `SecretProvider`.
- **Kafka/streaming processor bodies**: `TimeBasedKafkaSparkTaskProcessorBody` (однократное чтение брокерского интервала `[start,end)`, без checkpoint, идемпотентный MERGE по PRIMARY/UNIQUE); `ContinuousKafkaSparkTaskProcessorBody` (checkpointed StreamingQuery по одному/нескольким Kafka-источникам, разбиение по темам в foreachBatch, `maxIterations`, `maxOffsetsPerTrigger`/`maxBytesPerTrigger`, commit только после успешного MERGE); `KafkaSparkProcessorBodyAbstract` (общий поиск источников, wiring каталога, global temp views, рендеринг MERGE).

## Модуль: yarina-task-executor-spark-dq-app
*Исходные файлы: `./yarina-task-executor-spark-dq-app/doc/README.md`*

- **Spark DQ-приложение**: выполняет проверки Data Quality как Spark-submission (не long-running service); оценивает quality metrics для одного инкремента датасета, публикует результаты в Kafka и завершается.
- **Runtime-контракт**: `SparkProcessorApplicationDQ`, `sparkTaskProcessorDQBody`, `SparkTaskProcessorDQBody`/`QualityMetricRunner`; загружает включённые `QualityMetricsConf` для целевого датасета и выполняет их независимо.
- **Слои DQ-конфигурации**: колонки/constraints датасета (включая `constraintLevelCheck: dataQuality`) и `QualityMetricsConf` (test sets, metric, thresholds, expectations, severity).

## Модуль: yarina-task-executor-svc
*Исходные файлы: `./yarina-task-executor-svc/doc/readme.md`, `./yarina-task-executor-svc/doc/processors.md`, `./yarina-task-executor-svc/doc/properties.md`, `./yarina-task-executor-svc/doc/scaling.md`*

- **Приём и исполнение задач**: потребляет Kafka `scheduled_task_msg`; фильтрует по `taskExecutionServiceGroupName` и consumer `group.id`.
- **Блокировка, живость, параллелизм**: блокирует задачу в scheduler-svc, получает слитую конфигурацию, шлёт heartbeat, возвращает SUCCESS/FAILED/CONF_ERROR; concurrency ограничен consumer/thread pool.
- **TaskProcessors**: Spark (`sparkStandAloneClusterTaskProcessor`, REST `/v1/submissions`, приоритет sparkConf, polling/final status, abort при потере driver), State-model (`LockedStateTaskProcessor`, `SuccessStateTaskProcessor`, `DependencyCheckStateTaskProcessor`), JDBC (`JdbcTaskProcessor`, sqlTemplate-диалект, runtime-разрешение секретов).
- **Task bodies и масштабирование**: шаблонные SQL bodies (`AppendSQLProcessorBody`, `MergeSQLProcessorBody`, `CreateTableSQLProcessorBody`, `CompactTableSQLProcessorBody`) и Spark-only DQ body; вертикальное/горизонтальное/сегментное масштабирование.
- **Доменные настройки источников и секреты**: per-domain/per-datasource `service-properties` перекрывают config-svc при исполнении; Spark-задачи используют URL без credentials, защищённый `YarinaSecureJDBCTableCatalog`, разрешение паролей на Driver/Executor, вырезание security-опций.

## Модуль: yarina-task-proxy-for-spark
*Исходные файлы: `./yarina-task-proxy-for-spark/doc/readme.md`*

- **REST-прокси для Spark Submit**: принимает формат Spark Standalone REST API (`/v1/submissions/create`).
- **Очередь PostgreSQL и конкурентность**: диспетчеризация с `FOR UPDATE SKIP LOCKED`; блокировка одной строки kill через `FOR UPDATE NOWAIT`; contention возвращает HTTP 200 `success=false`.
- **Адаптеры кластеров**: Standalone, Kubernetes, YARN, MESOS (stub); адаптер выбирается при старте; контракт `createSubmission`, `killSubmission`, `getSubmissionStatus`, `clearCompleted`, default `postClear`.
- **Планировщики**: SubmissionScheduler (spark-submit на Virtual Threads), ClusterStatusScheduler (синхронизация статусов с кластером), CleanupScheduler (делегирует в `SparkProxyService.clear()`).
- **Управление задачами и модель статусов**: create/status (статус из БД), kill (без удаления строк, учёт final/WAITING), killall (незавершённые статусы), clear (терминальные записи старше retention, `<domain>:CONTROL`); статусы WAITING/SUBMITTED/RUNNING/FINISHED/FAILED/KILLED/ERROR/UNKNOWN с корректными маппингами K8s/YARN/Standalone.
- **Observability и безопасность**: Prometheus-метрики, Actuator, OAuth2/OIDC Keycloak, аудит-логирование, ответы ошибок через `GlobalExceptionHandler`.

## Модуль: yarina-task-proxy-for-spark-api
*Исходные файлы: Maven-модуль `yarina-task-proxy-for-spark-api`*

- **API/контракты Spark proxy**: общие DTO и контракты для сервиса Spark proxy и его клиентов (модели submission request/response/status, включая `ExternalStatus`).

## Модуль: yarina-task-proxy-for-spark-rest-client
*Исходные файлы: Maven-модуль `yarina-task-proxy-for-spark-rest-client`*

- **REST-клиент Spark proxy**: Java-клиент endpoints `yarina-task-proxy-for-spark`, используемый UI и интеграциями.

## Модуль: yarina-ui-svc
*Исходные файлы: `./yarina-ui-svc/doc/readme.md`, `./yarina-ui-svc/doc/arch/architecture.md`*

- **Единая веб-консоль (BFF)**: тонкий stateless-сервис, агрегирующий данные всех сервисов; React/Vite SPA в static resources сервиса.
- **Мониторинговые поверхности**: граф/статусы сервисов, Catalog (sources/schemas/datasets, model/DDL, lineage, constraints), Schedules (инстансы и DAG), SparkJobs (proxy create/status/kill/killall/clear), состояния интервалов датасетов, VCS log/object log панели.
- **Modelling workbench**: workspace из веток центрального Git-репозитория, создание/редактирование конфигурационных документов (schema form/raw YAML/visual editors), создание веток, отправка на review, deep link `?section=modeller&workspace=<id>`.
- **Workspace/Git интеграция**: `WorkspaceStorage` SPI (Local FS/S3), `WorkspaceManager/Seeder`, cleanup TTL; `VcsClient`/`GitVcsClient` (JGit), per-domain credentials, панель веток по доменам, workspace как пары `(domain, branch)`, review по доменам, поддержка произвольной раскладки репозитория, скоупинг `DomainLayout`.
- **Редакторы и автоматизация**: schema-driven form editor, raw YAML/CodeEditor, визуальные редакторы (ERDiagram, DataLineageDiagram, DAG) на React Flow; автоматизация lineage (endpoints/actions sources/receivers, транзитивное замыкание, layered layout).
- **Безопасность/RBAC/аудит**: Keycloak OAuth2 authorization code flow, CSRF-защита, domain-driven RBAC (`VIEWER`/`EDITOR`/`CONTROL`, `WORKSPACE_ADMIN`), владение workspace, admin-поверхность; действия пользователя через BFF аудируются под реальным username.

## Модуль: yarina-validators
*Исходные файлы: Maven-модуль `yarina-validators`*

- **Утилиты валидации**: общие компоненты/правила валидации, используемые модулями Yarina для проверки конфигураций и данных.