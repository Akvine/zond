# Проверки enterprise-приложений

[← Документация Zond](../README.md#документация)

В каталоге 66 правил с кодами от `jr:566` до `jr:631`. Уровень показывает последствия возможной ошибки.
`PROBABLE` означает вероятную проблему, `SUSPICION` требует дополнительной проверки контекста.
Уровень и уверенность имеют разные пороги. В отчёт с порогом `PROBABLE` не попадут гипотезы `SUSPICION`.

## Запуск

Команда ниже включает чтение манифестов и показ гипотез для одного запуска. Путь замените на корень приложения.

```bash
java -jar build/libs/zond-0.0.1-SNAPSHOT.jar --path=./service --scan-kubernetes=true --min-confidence=SUSPICION --report=enterprise.html
```

Можно выбрать отдельное правило через `--only=jr:566` или `--only=WriteAfterTransactionCommitRule`.
Чтобы проверить только новые правила в PowerShell, выполните

```powershell
$codes = (566..631 | ForEach-Object { "jr:$_" }) -join ','
java -jar build/libs/zond-0.0.1-SNAPSHOT.jar --path=./service "--only=$codes" --scan-kubernetes=true --min-confidence=SUSPICION
```

Дополнительные параметры файла настроек **самого Zond**. Первые две строки показывают значения по умолчанию.
Последние две строки иллюстрируют договорённости конкретного сервиса. Без бюджета или списка переходов Zond
не выводит эти ограничения из имён методов.

```properties
zond.rule.jr-566.max-call-depth=4
zond.rule.jr-620.max-concurrency=1024
zond.rule.jr-622.connection-budget=80
zond.transitions=Order.NEW->PAID,Order.NEW->CANCELLED,Order.PAID->SHIPPED
```

Каждая таблица содержит ссылки на реализации и наборы тестов с примерами срабатываний и исключений.

## Транзакции Spring

Для обработчика события проверяется синхронный путь к записи через однозначно определённые вызовы.
Учитываются стандартная фаза AFTER_COMMIT и явная фаза, вызов через прокси, REQUIRES_NEW и границы фоновых задач.
Ручные транзакционные обратные вызовы пропускаются. Для сравнения менеджеров нужны явные имена и пакет
в `@EnableJpaRepositories`. Для оценки пула нужны размер HikariCP и вложенное обращение к той же транзакционной инфраструктуре.
Один из сигналов — пул на одно соединение. Для более крупных пулов проверяется также размер пула исполнения асинхронных методов.
Проверка отката ищет перехват исключения при общем менеджере и продолжении работы. Фактический результат транзакции зависит от исключения.
Проверка таймаута учитывает явные паузы и максимальную из видимых сумм фиксированных задержек вызванных методов Spring Retry.
Реальное время сетевого запроса не оценивается.

[Парные тесты](../src/test/java/ru/akvine/zond/rules/EnterprisePersistenceRulesTest.java)

| Код | Проверка | Уровень | Уверенность |
|---|---|---|---|
| [jr:566](../src/main/java/ru/akvine/zond/rules/logical/WriteAfterTransactionCommitRule.java) | Запись после коммита может остаться без новой транзакции | CRITICAL | PROBABLE |
| [jr:567](../src/main/java/ru/akvine/zond/rules/concurrency/RequiresNewConnectionPoolExhaustionRule.java) | Вложенной транзакции может не хватить соединений HikariCP | CRITICAL | PROBABLE |
| [jr:568](../src/main/java/ru/akvine/zond/rules/logical/WrongTransactionManagerRule.java) | Менеджер транзакции отличается от указанного для репозитория | CRITICAL | PROBABLE |
| [jr:569](../src/main/java/ru/akvine/zond/rules/logical/RetryInsideFailedTransactionRule.java) | Повтор операции использует транзакцию после отметки rollback-only | CRITICAL | PROBABLE |
| [jr:570](../src/main/java/ru/akvine/zond/rules/logical/UnexpectedRollbackOnlyRule.java) | Перехвачено исключение участника общей транзакции с риском UnexpectedRollbackException | CRITICAL | PROBABLE |
| [jr:571](../src/main/java/ru/akvine/zond/rules/logical/TransactionTimeoutExceededRule.java) | Явное ожидание превышает таймаут транзакции | MAJOR | PROBABLE |
| [jr:572](../src/main/java/ru/akvine/zond/rules/logical/TransactionalEventFallbackMismatchRule.java) | Обработчик с fallbackExecution рассчитывает на успешный коммит | MAJOR | SUSPICION |

## Сущности и запросы

Правила жизненного цикла отслеживают прямые обращения к EntityManager, загруженные объекты, сеттеры, persist и flush.
Для обратной связи требуется `mappedBy` и новый дочерний объект. При условном UPDATE проверяются методы `@Modifying`,
JdbcTemplate и явно созданные запросы JPA или JDBC. Для пагинации нужен растущий счётчик PageRequest,
изменение фильтруемого поля на элементах выборки либо удаление выбранных строк. Загрузка коллекций проверяется по
`join fetch` или `@EntityGraph(attributePaths=...)` и объявлениям полей. Правило уникальности требует
одиночного результата findBy, одного поля и известной таблицы из миграций.

[Парные тесты](../src/test/java/ru/akvine/zond/rules/EnterprisePersistenceRulesTest.java)

| Код | Проверка | Уровень | Уверенность |
|---|---|---|---|
| [jr:573](../src/main/java/ru/akvine/zond/rules/logical/DetachedEntityAfterMergeRule.java) | После merge изменяется исходная сущность вместо управляемой копии | CRITICAL | PROBABLE |
| [jr:574](../src/main/java/ru/akvine/zond/rules/logical/InverseSideModificationRule.java) | Изменена коллекция mappedBy без установки обратной ссылки у нового объекта | CRITICAL | PROBABLE |
| [jr:575](../src/main/java/ru/akvine/zond/rules/logical/ConditionalUpdateResultIgnoredRule.java) | Пропущена проверка количества строк при условном изменении состояния | CRITICAL | PROBABLE |
| [jr:576](../src/main/java/ru/akvine/zond/rules/logical/PaginationOverChangingDatasetRule.java) | Растущий OFFSET пропускает строки после изменения условия выборки | CRITICAL | PROBABLE |
| [jr:577](../src/main/java/ru/akvine/zond/rules/logical/BulkUpdateWithoutVersionRule.java) | Массовый UPDATE версионируемой сущности обходит поле версии | CRITICAL | PROBABLE |
| [jr:578](../src/main/java/ru/akvine/zond/rules/logical/EntityRefreshLosesChangesRule.java) | Refresh может затереть изменения сущности до flush | CRITICAL | PROBABLE |
| [jr:579](../src/main/java/ru/akvine/zond/rules/logical/EntityManagerClearBeforeFlushRule.java) | Очистка persistence context при наличии неотправленных изменений | CRITICAL | PROBABLE |
| [jr:580](../src/main/java/ru/akvine/zond/rules/logical/MultipleBagFetchRule.java) | Запрос одновременно загружает несколько коллекций без индекса с риском MultipleBagFetchException | MAJOR | PROBABLE |
| [jr:581](../src/main/java/ru/akvine/zond/rules/performance/EntityGraphCartesianProductRule.java) | EntityGraph загружает несколько независимых коллекций с риском перемножения строк | MAJOR | PROBABLE |
| [jr:582](../src/main/java/ru/akvine/zond/rules/logical/NonUniqueSingleResultRule.java) | Запрос одной сущности по колонке без ограничения уникальности | MAJOR | SUSPICION |

## Потоки и асинхронные задачи

Ожидание задачи своего пула проверяется для явно созданных пулов Executors и вложенных лямбд.
Учитывается ожидание конкретного Future. Отдельно проверяются отброшенный этап CompletableFuture с ожиданием
родителя и повтор той же операции после TimeoutException. Для EntityManager требуется явный createEntityManager.
Несогласованные блокировки проверяются на прямых записях одного поля. Вложенные значения конкурентной карты
проверяются при создании простой коллекции в computeIfAbsent и последующем изменении.

[Парные тесты](../src/test/java/ru/akvine/zond/rules/EnterpriseConcurrencyRulesTest.java)

| Код | Проверка | Уровень | Уверенность |
|---|---|---|---|
| [jr:583](../src/main/java/ru/akvine/zond/rules/concurrency/ExecutorSelfDeadlockRule.java) | Единственный поток пула ожидает задачу из своей очереди | CRITICAL | PROBABLE |
| [jr:584](../src/main/java/ru/akvine/zond/rules/concurrency/ThreadPoolStarvationRule.java) | Рабочие потоки могут заблокироваться в ожидании задач своего ограниченного пула | CRITICAL | SUSPICION |
| [jr:585](../src/main/java/ru/akvine/zond/rules/exceptions/CompletableFutureExceptionLostRule.java) | Ожидание исходного CompletableFuture не передаёт ошибку отброшенного этапа | MAJOR | PROBABLE |
| [jr:586](../src/main/java/ru/akvine/zond/rules/concurrency/FutureTimeoutDoesNotStopWorkRule.java) | По таймауту запущена повторная запись, пока исходная задача может работать | CRITICAL | PROBABLE |
| [jr:587](../src/main/java/ru/akvine/zond/rules/concurrency/AsyncMutableArgumentRule.java) | Объект изменяется после передачи в фоновую задачу без ожидания | MAJOR | PROBABLE |
| [jr:588](../src/main/java/ru/akvine/zond/rules/concurrency/ConcurrentEntityManagerAccessRule.java) | Один явно созданный EntityManager используется параллельными задачами | CRITICAL | PROBABLE |
| [jr:589](../src/main/java/ru/akvine/zond/rules/concurrency/LockScopeMismatchRule.java) | Разные мониторы защищают изменения одного поля | CRITICAL | PROBABLE |
| [jr:590](../src/main/java/ru/akvine/zond/rules/concurrency/ConcurrentMapMutableValueRule.java) | Изменяемое значение конкурентной карты используется без синхронизации | MAJOR | PROBABLE |

## Очереди, повторы и контракты сообщений

Для ручного подтверждения учитываются передача данных слушателя в фоновую задачу и явное ожидание её результата.
Риск нарушения порядка остаётся гипотезой, пока требования потребителя неизвестны. Для сравнения ключей нужны две
отправки одного объекта в один топик. У outbox проверяется явная отметка об отправке после send.
Количество попыток берётся из явных maxAttempts или maxRetries. Для времени обработки пачки используются
`spring.kafka.consumer.max-poll-records` и `spring.kafka.consumer.properties.max.poll.interval.ms`,
для ShedLock — `lockAtMostFor`. Сравнение версий ограничено соседними Java record в одном пакете с суффиксами
`EventV1`, `MessageV1`, `CommandV1` или `PayloadV1` и следующей версией. Проверяются удаление и тип компонента,
а также простой JsonAlias. История Git, внешние реестры схем и настройки сериализатора не загружаются.

[Парные тесты](../src/test/java/ru/akvine/zond/rules/EnterpriseMessagingRulesTest.java)

| Код | Проверка | Уровень | Уверенность |
|---|---|---|---|
| [jr:591](../src/main/java/ru/akvine/zond/rules/concurrency/AckBeforeAsyncCompletionRule.java) | Сообщение подтверждается до завершения фоновой обработки | CRITICAL | PROBABLE |
| [jr:592](../src/main/java/ru/akvine/zond/rules/logical/RetryNonIdempotentOperationRule.java) | Повтор внешней записи без видимого ключа идемпотентности | CRITICAL | SUSPICION |
| [jr:593](../src/main/java/ru/akvine/zond/rules/performance/RetryMultiplicationRule.java) | Вложенные политики повторов перемножают число попыток | MAJOR | PROBABLE |
| [jr:594](../src/main/java/ru/akvine/zond/rules/performance/ConsumerProcessingTimeoutRule.java) | Время обработки пачки Kafka может превысить max.poll.interval.ms | MAJOR | PROBABLE |
| [jr:595](../src/main/java/ru/akvine/zond/rules/concurrency/KafkaOrderingViolationRule.java) | Обработчик Kafka передаёт записи в пул без сохранения порядка | CRITICAL | SUSPICION |
| [jr:596](../src/main/java/ru/akvine/zond/rules/logical/KafkaPartitionKeyMismatchRule.java) | Для одного объекта и топика Kafka выбраны разные ключи партиционирования | MAJOR | SUSPICION |
| [jr:597](../src/main/java/ru/akvine/zond/rules/logical/OutboxWithoutPublishConfirmationRule.java) | Запись outbox помечена отправленной до подтверждения Kafka | CRITICAL | PROBABLE |
| [jr:598](../src/main/java/ru/akvine/zond/rules/concurrency/DistributedLockLeaseTooShortRule.java) | Ожидание в задаче превышает срок действия блокировки ShedLock | CRITICAL | PROBABLE |
| [jr:599](../src/main/java/ru/akvine/zond/rules/logical/MessageSchemaBreakingChangeRule.java) | В новой версии record сообщения удалено поле или изменён его тип | CRITICAL | PROBABLE |

## Кеширование и Redis

Учитываются имена кеша, CacheConfig, ключи по умолчанию, простые ссылки SpEL на параметры и константные ключи.
Нестандартные генераторы и динамические CacheResolver пропускаются. В выражении return проверяется явное использование
параметра, отсутствующего в ключе. Ключи Redis проверяются по типу клиента, маске и совпадению ключа при раздельных set и expire.

[Парные тесты](../src/test/java/ru/akvine/zond/rules/EnterpriseCacheRulesTest.java)

| Код | Проверка | Уровень | Уверенность |
|---|---|---|---|
| [jr:600](../src/main/java/ru/akvine/zond/rules/logical/CacheKeyCollisionRule.java) | Два метода используют пересекающиеся ключи кеша для несовместимых типов | CRITICAL | PROBABLE |
| [jr:601](../src/main/java/ru/akvine/zond/rules/logical/CacheKeyMissingTenantRule.java) | В ключе кеша отсутствует идентификатор организации, влияющий на результат | CRITICAL | PROBABLE |
| [jr:602](../src/main/java/ru/akvine/zond/rules/logical/CacheKeyMissingParameterRule.java) | В ключе кеша пропущен параметр возвращаемого выражения | CRITICAL | PROBABLE |
| [jr:603](../src/main/java/ru/akvine/zond/rules/logical/CacheEvictKeyMismatchRule.java) | Ключ CacheEvict несовместим с ключом чтения кеша | CRITICAL | PROBABLE |
| [jr:604](../src/main/java/ru/akvine/zond/rules/performance/CacheStampedeRiskRule.java) | Дорогая загрузка кеша допускает одновременные обращения по одному ключу | MAJOR | SUSPICION |
| [jr:605](../src/main/java/ru/akvine/zond/rules/performance/RedisKeysInProductionRule.java) | Поиск по маске KEYS может заблокировать сервер Redis | MAJOR | PROBABLE |
| [jr:606](../src/main/java/ru/akvine/zond/rules/logical/RedisNonAtomicExpirationRule.java) | Запись Redis и установка срока жизни выполняются раздельно | MAJOR | PROBABLE |

## Денежные расчёты и состояния

Для валют используются литералы в Money.of и аналогичных фабриках. Округление и проценты проверяются в простых
выражениях BigDecimal. Для остатка нужны известные сумма, число частей и масштаб, цикл с фиксированной границей
и одинаковыми выплатами. Для отрицательного значения требуется положительный контракт параметра.
Переход статуса проверяется в ветке сравнения текущего состояния с константой. Список разрешений берётся
из `zond.transitions` или явной проектной аннотации `@AllowedTransition(from=..., to=...)`.
Запись в настройках имеет вид `Тип.ИСХОДНОЕ->ЦЕЛЕВОЕ`. Для одного исходного состояния перечислите все допустимые цели.
Состояния, для которых список не задан, пропускаются.

[Парные тесты](../src/test/java/ru/akvine/zond/rules/EnterpriseFinanceRulesTest.java)

| Код | Проверка | Уровень | Уверенность |
|---|---|---|---|
| [jr:607](../src/main/java/ru/akvine/zond/rules/logical/MoneyCurrencyMismatchRule.java) | В денежной операции участвуют разные явно заданные валюты | CRITICAL | PROBABLE |
| [jr:608](../src/main/java/ru/akvine/zond/rules/logical/PrematureRoundingRule.java) | Промежуточный денежный результат округляется до следующего умножения | MAJOR | SUSPICION |
| [jr:609](../src/main/java/ru/akvine/zond/rules/logical/InconsistentRoundingModeRule.java) | Для одного значения и масштаба применены разные способы округления | MAJOR | SUSPICION |
| [jr:610](../src/main/java/ru/akvine/zond/rules/logical/PercentageScaleMismatchRule.java) | Процент умножается на сумму без преобразования в долю | MAJOR | SUSPICION |
| [jr:611](../src/main/java/ru/akvine/zond/rules/logical/AmountDistributionRemainderRule.java) | Равные округлённые выплаты в сумме отличаются от исходной величины | CRITICAL | PROBABLE |
| [jr:612](../src/main/java/ru/akvine/zond/rules/logical/NegativeAmountNotHandledRule.java) | Отрицательное значение передано в операцию с положительной суммой | MAJOR | PROBABLE |
| [jr:613](../src/main/java/ru/akvine/zond/rules/concurrency/BalanceCheckOutsideAtomicUpdateRule.java) | Баланс проверяется и списывается раздельно без видимой защиты от конкурентного изменения | CRITICAL | PROBABLE |
| [jr:614](../src/main/java/ru/akvine/zond/rules/logical/InvalidStateTransitionRule.java) | Переход статуса противоречит явному списку разрешённых переходов | CRITICAL | PROBABLE |

## Reactor и WebFlux

Сигналы основаны на типах Mono и Flux, известных фабриках, операциях реактивных репозиториев и цепочках WebClient.
Правила различают возвращаемое значение и отброшенное выражение, подписку на одну холодную операцию и
повторное использование кешированного результата. Ограничение конкурентности проверяется по явно заданному
числовому аргументу или Integer.MAX_VALUE. Скрытые подписки в библиотечном коде не моделируются.

[Парные тесты](../src/test/java/ru/akvine/zond/rules/EnterpriseReactiveRulesTest.java)

| Код | Проверка | Уровень | Уверенность |
|---|---|---|---|
| [jr:615](../src/main/java/ru/akvine/zond/rules/streams/IgnoredReactivePublisherRule.java) | Результат холодной реактивной операции отброшен без подписки | CRITICAL | PROBABLE |
| [jr:616](../src/main/java/ru/akvine/zond/rules/streams/ReactiveOperatorResultIgnoredRule.java) | Результат реактивного оператора потерян, исходная цепочка остаётся прежней | MAJOR | PROBABLE |
| [jr:617](../src/main/java/ru/akvine/zond/rules/streams/ReactiveMapInsteadOfFlatMapRule.java) | Оператор map создаёт вложенный Publisher, который не разворачивается | MAJOR | PROBABLE |
| [jr:618](../src/main/java/ru/akvine/zond/rules/streams/MultipleColdPublisherSubscriptionsRule.java) | Повторная подписка заново запускает холодную операцию | CRITICAL | PROBABLE |
| [jr:619](../src/main/java/ru/akvine/zond/rules/streams/ReactiveTransactionDetachedRule.java) | Ручная подписка отделяет запись от реактивной транзакции | CRITICAL | PROBABLE |
| [jr:620](../src/main/java/ru/akvine/zond/rules/performance/ReactiveUnboundedConcurrencyRule.java) | Для реактивного запуска операций задана практически неограниченная конкурентность | MAJOR | PROBABLE |
| [jr:621](../src/main/java/ru/akvine/zond/rules/streams/ReactiveErrorConvertedToSuccessRule.java) | Ошибка реактивной записи заменена успешным завершением | MAJOR | PROBABLE |

## Настройки, миграции и инфраструктура

Для бюджета соединений используются размер пула HikariCP и число реплик одного Deployment или StatefulSet.
При отсутствии манифеста расчёт ведётся на один экземпляр. Лимит задаётся в настройках Zond либо берётся из
`database.max-connections` проверяемого приложения, если проект использует это свойство. Несколько неоднозначных
развёртываний пропускаются. Для памяти сравниваются -Xmx в аргументах или переменных JVM и limits.memory
в одном контейнере. Для остановки проверяются terminationGracePeriodSeconds и spring.lifecycle.timeout-per-shutdown-phase.

Сравнение таймаутов MVC и HTTP-клиента, а также одноимённых retry и timelimiter Resilience4j даёт гипотезу.
Для периодической задачи нужны Async, fixedRate и явно видимое ожидание. Для числа партиций нужен TopicBuilder
с именем топика и явным количеством партиций. Сверка длины ищет перенос значения геттера DTO с Size или Length
в сеттер сущности с колонкой известной длины. Проверка часовых поясов сравнивает Hibernate JDBC и параметры JDBC URL.
Проверка профилей ограничена одним явно активным профилем, простыми условиями Profile и прямыми зависимостями
Spring-бинов. Плейсхолдеры и неизвестные значения не подменяются произвольными числами.

[Парные тесты](../src/test/java/ru/akvine/zond/rules/EnterpriseDeploymentRulesTest.java)

| Код | Проверка | Уровень | Уверенность |
|---|---|---|---|
| [jr:622](../src/main/java/ru/akvine/zond/rules/resources/DatabaseConnectionBudgetExceededRule.java) | Лимит соединений базы меньше суммарного размера пулов реплик | MAJOR | PROBABLE |
| [jr:623](../src/main/java/ru/akvine/zond/rules/resources/JvmHeapExceedsContainerMemoryRule.java) | Максимальная куча JVM достигает лимита памяти контейнера | CRITICAL | PROBABLE |
| [jr:624](../src/main/java/ru/akvine/zond/rules/resources/ShutdownTimeoutMismatchRule.java) | Период остановки Kubernetes короче таймаута фазы завершения Spring | MAJOR | PROBABLE |
| [jr:625](../src/main/java/ru/akvine/zond/rules/resources/HttpTimeoutChainMismatchRule.java) | Таймаут входящего запроса меньше ожидания ответа зависимого HTTP-сервиса | MAJOR | SUSPICION |
| [jr:626](../src/main/java/ru/akvine/zond/rules/resources/RetryBudgetExceededRule.java) | Паузы между попытками превышают общий таймаут операции | MAJOR | SUSPICION |
| [jr:627](../src/main/java/ru/akvine/zond/rules/concurrency/ScheduledJobOverlapRule.java) | Период запуска меньше длительности работы асинхронной задачи | MAJOR | PROBABLE |
| [jr:628](../src/main/java/ru/akvine/zond/rules/performance/KafkaConcurrencyExceedsPartitionsRule.java) | Для одного топика задано больше потребителей, чем партиций | MAJOR | PROBABLE |
| [jr:629](../src/main/java/ru/akvine/zond/rules/logical/MigrationEntityLengthMismatchRule.java) | DTO допускает более длинную строку, чем колонка назначения по миграциям | MAJOR | PROBABLE |
| [jr:630](../src/main/java/ru/akvine/zond/rules/datetime/DatabaseTimezoneMismatchRule.java) | Часовые пояса JDBC и Hibernate используют разные правила смещения | MAJOR | SUSPICION |
| [jr:631](../src/main/java/ru/akvine/zond/rules/logical/ProfileSpecificBeanMissingRule.java) | В явно активном профиле нет подходящего бина для обязательной зависимости | MAJOR | PROBABLE |

[Дополнительные проверки границ анализа](../src/test/java/ru/akvine/zond/rules/EnterpriseBoundariesTest.java)
