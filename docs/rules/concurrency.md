# Многопоточность и очереди сообщений

[← Документация Zond](../../README.md#документация)

- [Общие объекты с изменяемым состоянием](#общие-объекты-с-изменяемым-состоянием)
- [Очереди сообщений](#очереди-сообщений)
- [Отказ блокировки, прокси и остановка пулов](#отказ-блокировки-прокси-и-остановка-пулов)

## Общие объекты с изменяемым состоянием

Бин Spring по умолчанию один на все приложение (singleton), и им одновременно пользуются все потоки.
Правила jr:360 и jr:361 ищут объекты, для которых это опасно.

| Правило | Что находит |
|---|---|
| jr:360 | объект с изменяемым состоянием объявлен бином без `@Scope("prototype")` либо создан в поле бина-одиночки |
| jr:361 | общий объект перенастраивают во время работы, либо один из потребителей настраивает бин, внедренный и в другие классы |

**Что считается объектом с состоянием (jr:360).** Не любой изменяемый класс, а те, что не рассчитаны на
несколько потоков или хранят данные одного использования:

- форматы и календарь: `SimpleDateFormat`, `DecimalFormat`, `NumberFormat`, `MessageFormat`, `Calendar`;
- криптография: `MessageDigest`, `Cipher`, `Mac`, `Signature`;
- XML: `DocumentBuilder`, `SAXParser`, `Transformer`, `XPath`, `Marshaller`, `Unmarshaller`;
- изменяемые заготовки: `WebClient.Builder`, `RestClient.Builder`, `Jackson2ObjectMapperBuilder`,
  `SimpleMailMessage`, `MimeMessageHelper`;
- соединения: `java.sql.Connection`, `Statement`, `KafkaConsumer`, `Jedis`, `EntityManager`, созданный
  вручную через `createEntityManager()`;
- в полях бинов еще `StringBuilder` и `StopWatch`.

**`RestTemplate` и `ObjectMapper` в этот список не входят намеренно.** Они потокобезопасны, пока их не
перенастраивают, и одиночкой им быть положено: создавать их на каждый вызов дорого (это ловит jr:240).
Опасна перенастройка — ее и ищет jr:361:

- **во время работы:** `objectMapper.configure(...)`, `restTemplate.getInterceptors().add(...)`,
  `jdbcTemplate.setFetchSize(...)`, `transactionTemplate.setPropagationBehavior(...)`,
  `rabbitTemplate.setExchange(...)` в обычном методе. Изменение достается всем потокам, а в список
  перехватчиков при каждом вызове добавляется еще один элемент;
- **при запуске, но чужого бина:** класс настраивает в конструкторе или `@PostConstruct` бин, который
  внедрен еще и в другие классы, — настройка меняет его поведение и для них.

Что правила советуют и чего не трогают:

- Объекту с состоянием — `@Scope("prototype")`: каждая точка внедрения получает свой экземпляр. Если новый
  экземпляр нужен на каждый вызов, его берут через `ObjectProvider<T>` или метод с `@Lookup`, а не через
  `ApplicationContext.getBean()`: так зависимость остается видна контейнеру (ручной поиск ловит jr:164).
- Для перенастройки — отдельный экземпляр: `objectMapper.copy()`, свой `RestTemplate` через
  `RestTemplateBuilder`, бин с `@Qualifier` либо тот же prototype.
- Не считаются находкой: настройка своего объекта (`new RestTemplate()` в поле) при запуске; настройка в
  классах `@Configuration` и реализациях `...Configurer` / `...Customizer`; бин с `@Qualifier`; бин,
  объявленный с областью prototype; копия и локальная переменная; поле, к которому обращаются только под
  `synchronized`.
- Проверяются типы по именам из списка; одноименный класс самого проекта пропускается, а `Connection`,
  `Statement` и `ResultSet` учитываются только при импорте из `java.sql`.

### Устаревшие синхронизированные коллекции

| Правило | Что находит | Уровень |
|---|---|---|
| jr:426 | `new Hashtable`, `new Vector`, `new Stack` и обертка `Collections.synchronized...` в общем поле | MINOR |

У `Hashtable`, `Vector` и `Stack` каждый метод `synchronized`: блокировка берется на каждый вызов, даже если
коллекцию видит один поток, а составные действия (проверить и добавить, обойти) атомарными все равно не
становятся. `Hashtable` к тому же не принимает null - `put(key, null)` бросит `NullPointerException`. Обертка
`Collections.synchronizedList/Map/Set(...)` дает то же самое: одна блокировка на всю коллекцию, а обход и
составные действия приходится отдельно заключать в `synchronized (list)` - об обходе без него говорит
jr:245.

```java
// jr:426: каждый вызов ждет общую блокировку, а if (!contains) add - все равно гонка
private final List<Session> sessions = Collections.synchronizedList(new ArrayList<>());
private final Map<String, Client> clients = new Hashtable<>();

// коллекции java.util.concurrent делают составные действия сами
private final List<Session> sessions = new CopyOnWriteArrayList<>();
private final Map<String, Client> clients = new ConcurrentHashMap<>();
clients.computeIfAbsent(id, this::connect);
```

- **Замена.** `Hashtable` - `HashMap`, а для нескольких потоков `ConcurrentHashMap`; `Vector` - `ArrayList`
  либо `CopyOnWriteArrayList`; `Stack` - `ArrayDeque` (у `Stack` к тому же обход идет снизу вверх, а не в
  порядке `pop()`). Для обертки совет зависит от того, что обернуто: `ArrayList` - `CopyOnWriteArrayList`
  или `ConcurrentLinkedQueue`, `LinkedList` - `ConcurrentLinkedDeque`, `HashMap` - `ConcurrentHashMap`,
  `HashSet` - `ConcurrentHashMap.newKeySet()`, `TreeMap` и `TreeSet` - `ConcurrentSkipListMap` и
  `ConcurrentSkipListSet`.
- **Обертка считается только в общем поле:** статическом поле любого класса либо поле singleton-бина -
  в том числе присвоенном в конструкторе. В локальной переменной и в поле обычного объекта она лишняя, а
  не опасная.
- **Не считаются.** Обертки над `LinkedHashMap` (порядок, LRU на `removeEldestEntry`), `WeakHashMap`,
  `IdentityHashMap` и анонимными классами: конкурентной замены в JDK у них нет, и обертка - честный выбор.
  `Hashtable` и `Vector` для старых API, которые сами их требуют: окружение JNDI (`new InitialDirContext(env)`,
  `env.put(Context.PROVIDER_URL, ...)`) и модели Swing (`DefaultTableModel`, `JComboBox`, `JList`). `Properties`
  (наследник `Hashtable`) не считается. Тесты не проверяются.

## Очереди сообщений

Правила jr:363 – jr:368 проверяют работу с RabbitMQ и Kafka: слушателей (`@RabbitListener`,
`@KafkaListener`, `@JmsListener`, `@SqsListener`) и отправку через `RabbitTemplate`, `KafkaTemplate`,
`JmsTemplate`, `StreamBridge`.

| Правило | Что находит |
|---|---|
| jr:363 | слушатель ловит `Exception` / `RuntimeException` / `Throwable` и только пишет в лог — сообщение потеряно |
| jr:364 | слушатель бросает исключение, а в проекте нет ни очереди ошибок, ни ограничения повторов |
| jr:365 | сообщение отправляется внутри `@Transactional`-метода, до коммита |
| jr:366 | результат `kafkaTemplate.send(...)` никто не проверяет |
| jr:367 | ручное подтверждение: до обработки, не на всех ветках либо ни разу |
| jr:368 | слушатель создает запись в БД без защиты от повторной доставки |
| jr:396 | режим подтверждения `NONE` у слушателя RabbitMQ: сообщение удаляется из очереди до обработки |

- **jr:363** смотрит только на `try`, который охватывает работу слушателя целиком. Сохранение сбойного
  сообщения, отправка в другую очередь, проброс исключения — обработка, а не потеря. Конкретное исключение
  (`JsonProcessingException`) ловят намеренно. `try` вокруг одного элемента пачки и слушатель с ручным
  подтверждением — случаи других правил.
- **jr:364** — одна находка на брокера, у первого слушателя; в сообщении сказано, сколько их всего.
  Для RabbitMQ защитой считаются `default-requeue-rejected=false`, `retry.enabled=true`,
  `x-dead-letter-exchange`, `AmqpRejectAndDontRequeueException`, свой обработчик ошибок, `basicNack`;
  для Kafka — `DeadLetterPublishingRecoverer`, `@RetryableTopic`, `DefaultErrorHandler`. Правило не
  разбирает, как именно это настроено: достаточно, что настроено. Слушатель, который сам глушит все
  исключения, в счет не идет — им занимается jr:363.
- **jr:365** ищет отправку и в самом методе, и в методах, которые он вызывает (`max-call-depth`).
  Не считаются: транзакция `readOnly`, отправка из `afterCommit()` и из `@Async`-метода, проект
  с транзакционным отправителем (`spring.kafka.producer.transaction-id-prefix`, `KafkaTransactionManager`,
  `setChannelTransacted`).
- **jr:366** молчит, если результат используется (`whenComplete`, `get`, `return`), если в проекте есть
  свой `ProducerListener` и внутри `executeInTransaction`.
- **jr:367** относится к слушателям с параметром `Acknowledgment` (Kafka) или `Channel` (RabbitMQ).
  Для `Channel` находка «ни разу не подтверждает» выдается только при `ackMode = "MANUAL"`: без ручного
  режима канал нужен для другого. Объект, переданный в другой метод, считается подтвержденным там.
- **jr:368** — подозрение: защита может стоять в базе. Вставкой считается сохранение объекта, созданного
  в этом же коде (`new`, билдер, преобразователь), и `insert` через `JdbcTemplate`. Защитой — поиск в том же
  репозитории перед сохранением, перехват `DataIntegrityViolationException`, `on conflict` / `merge`
  в запросе, имена со словами `idempot`, `dedup`, `duplicate`.

- **jr:396** смотрит и настройки (`spring.rabbitmq.listener.simple.acknowledge-mode=none`, то же для
  `direct`), и код: `setAcknowledgeMode(AcknowledgeMode.NONE)`, `@RabbitListener(ackMode = "NONE")`.
  Настройки тестов и профилей разработки не считаются. Находка «подтверждена».

## Отказ блокировки, прокси и остановка пулов

Правила jr:456 – jr:462 ищут код, который рассчитан только на удачный исход: блокировка возьмется сразу,
запись никто не изменит, прокси бина уже готов, задачи пула успеют завершиться. Сюда же по смыслу относится
jr:371 из [предыдущего раздела](database.md#гонки-и-целостность-в-базе).

| Правило | Что находит | Уровень |
|---|---|---|
| jr:456 | пессимистическая блокировка строки (`@Lock(PESSIMISTIC_WRITE)`, `FOR UPDATE`, `entityManager.lock`) без перехвата `LockTimeoutException` / `PessimisticLockException` и без повтора | MAJOR |
| jr:457 | `@Transactional` с изоляцией `REPEATABLE_READ` или `SERIALIZABLE`, транзакцию никто не повторяет | MAJOR |
| jr:458 | сущность с `@Version` читают, меняют и сохраняют без повтора и без перехвата `OptimisticLockException` | MAJOR |
| jr:459 | остановка пула потоков без плавного завершения: `shutdown()` без `awaitTermination()`, ожидание без `shutdownNow()` по таймауту и при `InterruptedException` | MAJOR |
| jr:460 | расчет на прокси в `@PostConstruct` и `afterPropertiesSet()`: `@Transactional`, `@Async`, `@Retryable` на самом методе инициализации и вызов таких методов через ссылку на свой бин | MAJOR |
| jr:461 | `final` класс и открытый `final` метод в бине, для которого Spring создает прокси: поля прокси пусты | CRITICAL |
| jr:462 | обработчик исключения базы данных отдает клиенту текст исключения | MAJOR |

- **Кто отвечает за отказ (jr:456 – jr:458).** Три правила ищут одно и то же: путь от точки входа до
  операции, на котором отказа никто не ждет, — тогда исключение уходит клиенту ошибкой 500. Ответом на отказ
  считаются:
  - `try`-`catch` вокруг операции либо вокруг вызова метода выше по цепочке — с исключением блокировки,
    его предком (`DataAccessException`, `PersistenceException`) или общим `Exception`;
  - `@Retryable` (Spring Retry, Spring Framework 7) и `@Retry` (Resilience4j) на методе или на его классе;
  - вызов внутри обертки с повтором: `retryTemplate.execute(...)`, `Retry.decorateSupplier(...)`;
  - слушатель очереди (`@KafkaListener`, `@RabbitListener`) и `@Scheduled`: сообщение брокер доставит
    снова, задача выполнится в следующий раз.

  Цепочка вызовов просматривается вверх на `max-call-depth` шагов (по умолчанию 3); о цепочке длиннее
  ничего не известно, и правило о ней молчит. Если в проекте есть `@ExceptionHandler` или `ExceptionMapper`
  для такого исключения (`PessimisticLockingFailureException`, `CannotAcquireLockException`,
  `OptimisticLockingFailureException`, `ConcurrencyFailureException` и подобных), правило молчит целиком:
  клиент получит осмысленный ответ, где бы операция ни сорвалась. Обработчик общего исключения
  (`Exception`, `DataAccessException`) отдает ту же ошибку 500 и ответом не считается.
- **jr:456.** Блокировкой считаются: метод репозитория с `@Lock(PESSIMISTIC_READ / PESSIMISTIC_WRITE /
  PESSIMISTIC_FORCE_INCREMENT)` либо с `FOR UPDATE` / `FOR SHARE` в `@Query`, в том числе объявленный
  в базовом интерфейсе; `entityManager.find / lock / refresh` и `query.setLockMode` с
  `LockModeType.PESSIMISTIC_*`. Чем закончится ожидание, зависит от базы и настроек: таймаут
  (`LockTimeoutException`), взаимная блокировка или `NOWAIT` (`PessimisticLockException`); Spring переводит
  их в `CannotAcquireLockException` и `PessimisticLockingFailureException`. Не считаются запросы, которые
  занятые строки пропускают: `SKIP LOCKED`, подсказка `jakarta.persistence.lock.timeout = -2`.
  `SELECT ... FOR UPDATE` в `JdbcTemplate` и jOOQ правило не видит.
- **jr:457.** При строгой изоляции база сама откатывает одну из транзакций, работающих с одними строками:
  ошибка сериализации (`could not serialize access`), взаимная блокировка. Это штатный исход, рассчитанный
  на повтор транзакции целиком. Транзакция `readOnly` не проверяется. Аннотация на классе — одна находка
  с перечнем открытых методов, которые никто не повторяет. Изоляцию, заданную не в аннотации (настройка
  пула соединений, `TransactionTemplate.setIsolationLevel`), правило не видит.
- **jr:458.** Записью считается сущность с `@Version` (в самом классе либо в предке из проекта), которую
  в этом же методе прочитали из репозитория или `EntityManager`, а затем удалили, либо изменили
  (`order.setStatus(...)`, `order.cancel()`, `mapper.update(order, request)`) и сохранили (`save`,
  `saveAndFlush`, `merge`), либо изменили внутри `@Transactional`-метода — там сохранять явно не нужно.
  Находка одна на метод и стоит на строке, где изменение уходит в базу. Не считаются: новая запись
  (`new Order(...)`: вставка версию не сверяет), чтение с блокировкой строки (`@Lock`, `ForUpdate` / `Lock`
  в имени метода), транзакция `readOnly`, сущность, которую только прочитали, вызов-проверка
  (`order.validate()`). `@Retryable` на самом `@Transactional`-методе ответом считается: Spring Retry
  с версии 2.0.1 и Spring Framework 7 ставят повтор снаружи транзакции, и каждая попытка идет в новой.
  В Spring Retry старше порядок двух аннотаций не определен: там повтор надежнее ставить на вызывающий метод.
- **jr:459.** Плавная остановка — три шага: `shutdown()` (новых задач не принимать), `awaitTermination(...)`
  (дождаться тех, что идут), `shutdownNow()` (прервать оставшиеся, если время вышло либо само ожидание
  прервано; при `InterruptedException` еще и восстановить флаг прерывания). Проверяются пулы JDK и Guava
  (`ExecutorService`, `ThreadPoolExecutor`, `ForkJoinPool`); у `ThreadPoolTaskExecutor` `shutdown()` ждет
  задачи сам, по своим настройкам. Находки:
  - `shutdown()` на поле без `awaitTermination()` где-либо в классе;
  - `awaitTermination()` без `shutdownNow()`: время вышло, а пул работает дальше;
  - `catch (InterruptedException)` вокруг ожидания без `shutdownNow()`. О потерянном флаге прерывания
    сообщает jr:126, здесь он только упоминается;
  - `InterruptedException` из `awaitTermination()` уходит из метода (`throws`), а `shutdownNow()` нет
    ни в `catch`, ни в `finally`;
  - `shutdown()` локального пула, задач которого никто не дождался, — «подозрение»: их могли оставить
    в фоне намеренно;
  - один `shutdownNow()` в `@PreDestroy`, `destroy()`, `close()`, `stop()` — MINOR и «подозрение»:
    прервать задачи сразу тоже могли намеренно.

  Не считаются: `try`-with-resources и `close()` (с Java 19 ждет сам); пул, отданный другому методу
  (`MoreExecutors.shutdownAndAwaitTermination(pool, ...)`); локальный пул, результаты задач которого уже
  собраны (`invokeAll`, `future.get()`, `join()`, `latch.await()`); `while (!pool.awaitTermination(...))` —
  в части таймаута; `shutdownNow()` в `finally`; метод `main`. Отброшенный результат `awaitTermination()`
  показывает jr:180.
- **jr:460.** `@PostConstruct` и `afterPropertiesSet()` контейнер вызывает на самом объекте, а прокси для
  бина создает после них. Находки:
  - `@Transactional`, `@Async`, `@Retryable`, `@Cacheable`, аннотации Resilience4j на самом методе
    инициализации: выполнить их некому;
  - `@Transactional` на классе, если открытый метод инициализации обращается к репозиторию — сам либо
    через свои методы;
  - вызов своего метода с такой аннотацией через ссылку на свой же бин — поле `self`,
    `context.getBean(Own.class)`, `ObjectProvider<Own>`, `(Own) AopContext.currentProxy()` — из метода
    инициализации либо из своих методов, которые он вызывает (до двух вызовов вглубь): бин еще создается,
    и вызов пройдет мимо прокси либо закончится `BeanCurrentlyInCreationException`.

  Вызов через `this` (`init() { loadAll(); }`) здесь не повторяется: он идет мимо прокси из любого метода,
  и о нем сообщают jr:2, jr:56, jr:60 и jr:157. Поле с типом интерфейса, который класс реализует, считается
  ссылкой на себя только по имени (`self`, `selfProxy`). Исправление одно: перенести работу в обработчик
  `ApplicationReadyEvent`, `ApplicationRunner` или `SmartInitializingSingleton` либо открыть транзакцию
  явно через `TransactionTemplate`.
- **jr:461.** Прокси — наследник класса бина, созданный CGLIB. Он создается без вызова конструктора,
  поэтому его собственные поля пусты, а работу он передает настоящему объекту через переопределенные
  методы. `final` метод переопределить нельзя: вызов через бин выполняется на самом прокси и вместо
  внедренной зависимости получает `null`. Находки:
  - открытый `final` метод, который обращается к полю объекта — сам либо через закрытые и `final` методы
    (до трех вызовов вглубь);
  - `final` метод с аннотацией, которую выполняет прокси (`@Async`, `@Retryable`, `@Cacheable`,
    `@PreAuthorize`): она не сработает;
  - `final` класс с такой аннотацией: прокси от него не создать.

  Прокси создается, если на классе или на его неприватном методе стоит `@Transactional`, `@Async`,
  `@Retryable`, `@Cacheable` / `@CachePut` / `@CacheEvict`, `@PreAuthorize` / `@Secured` / `@RolesAllowed`,
  аннотация Resilience4j или `@SchedulerLock`, а на классе — еще и `@Validated`, `@RefreshScope`,
  `@RequestScope`, `@SessionScope`. Не считаются: статическое поле и константа (`final` с литералом);
  `final` метод, который полей не трогает либо только вызывает обычные открытые методы — такой вызов уходит
  настоящему объекту; неоткрытый `final` метод — его вызывают изнутри, на настоящем объекте;
  `@Transactional` на `final` методе и в `final` классе — это находки jr:59. Правило исходит из прокси
  CGLIB, как по умолчанию в Spring Boot; при `spring.aop.proxy-target-class=false` и бине за интерфейсом
  прокси строится по интерфейсу, и `final` ему не мешает.
- **jr:462.** В тексте исключения базы — SQL-запрос, имена таблиц, колонок и ограничений, адрес сервера.
  Проверяются методы с `@ExceptionHandler`, `toResponse` у `ExceptionMapper` и `catch` в классах
  `@RestController` / `@Controller`. Исключения базы: `SQLException` и все `*SQL*Exception` /
  `*Jdbc*Exception`, `DataAccessException` с наследниками (`DataIntegrityViolationException`,
  `BadSqlGrammarException`), `PersistenceException`, `JDBCException`, `ConstraintViolationException` из
  `org.hibernate`. Одноименное исключение Bean Validation не проверяется: его текст клиенту и предназначен.
  Утечкой считаются `e.getMessage()`, `getMostSpecificCause()`, `getRootCause()`, `getCause()`, `getSQL()`,
  `getSQLState()`, `getConstraintName()`, `ExceptionUtils.getRootCauseMessage(e)`, склейка `"..." + e`
  и само исключение в теле ответа (`body(e)`). Не считаются: запись в лог; проверка текста
  (`e.getMessage().contains("uk_users_email")`, `e.getCause() instanceof PSQLException`) — по нему выбирают
  ответ, а не отдают его; текст в переменной, которую только пишут в лог. В `catch` контроллера находка —
  только то, что явно уходит в ответ: `return`, `body(...)`, `sendError(...)`, `ResponseStatusException`.
  Исключения «запись не найдена» (`EntityNotFoundException`, `EmptyResultDataAccessException`)
  не проверяются: их текст обычно пишет само приложение. Обработчик с параметром общего типа (`Exception`)
  проверяет jr:153.
