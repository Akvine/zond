# Частные случаи

[← Документация Zond](../../README.md#документация)

- [Примеры из рабочих проектов](#примеры-из-рабочих-проектов)
- [Примеры из открытых проектов](#примеры-из-открытых-проектов)
- [Выборочная проверка на 73 проектах](#выборочная-проверка-на-73-проектах)
- [Вызванный метод в месте вызова](#вызванный-метод-в-месте-вызова)
- [Какие потоки доходят до кода](#какие-потоки-доходят-до-кода)

## Примеры из рабочих проектов

В таблице собраны примеры из реальных проектов, на которых правила раньше выдавали ложные предупреждения.
Искать проверку на странице удобнее по коду правила, например `jr:324`.

| Правило | Что больше не считается находкой |
|---|---|
| jr:6, внедрение через поле | Экран интерфейса Jmix, CUBA, Vaadin (`@UiController`, наследник `Screen`, `StandardEditor`): его создает фреймворк конструктором без параметров, и внедрить иначе нельзя |
| jr:182, геттер отдает коллекцию | У поля есть сеттер: класс — носитель данных, и его состояние и так меняют снаружи |
| jr:63, jr:94 и другие правила «в цикле» | `optional.map(...)` — лямбда выполняется не больше раза; постраничный цикл со смещением, номером страницы или курсором; запрос в `catch` |
| jr:105, потерянная причина | Пойманное исключение записано в лог целиком: стек сохранен |
| jr:191, повторная запись исключения | Запись лога и выход с исключением находятся на разных ветках. Передача только текста `ex.getMessage()` новому исключению не переносит исходный стек. |
| jr:187, в логе только текст | Исключение выбрасывается дальше само либо причиной нового; `InterruptedException` |
| jr:23, `catch (Exception)` | Уборка в блоке `finally`, если исключение ушло в лог |
| jr:208, данные запроса в логе | Число, дата, `UUID` — перевода строки в них нет. Объект целиком получает уверенность «подозрение» |
| jr:237, ссылка вне транзакции | `getById` у своего сервиса: ленивую ссылку отдают только репозиторий и `EntityManager` |
| jr:49, `toMap` без слияния | Ключ — `Map.Entry::getKey`. Ключ-идентификатор (`getId`) получает «подозрение» |
| jr:293, `UPDATE` без `WHERE` | Заполнение колонки, добавленной выше в этом же файле миграции |
| jr:336, смена типа колонки | `MODIFY col NULL` / `NOT NULL` меняет обязательность, а не тип |
| jr:289, тип без параметра | Одноименный класс не из JDK: `Queue` из `org.springframework.amqp.core` |
| jr:286, приведение `long` к `int` | `(int) Math.min(...)`: значение уже ограничено |
| jr:277, вложенный объект без `@Valid` | Класс, до которого валидатор не доходит: ответ, внутренний объект |
| jr:169, деньги в `double` | `amount` рядом с `price` — количество, а не сумма |
| jr:204, секрет в настройках | `{{ .Values.secret }}` из шаблона Helm и `@token@` из сборки Maven |
| jr:195, повтор строки | Текст сообщения: в логе, в исключении, в проверке аргумента |
| jr:40, магическое число | Число рядом с единицей измерения: `Duration.ofSeconds(30)`, `tryLock(5, TimeUnit.SECONDS)` |
| jr:10, `LocalDateTime.now()` | Одна находка на файл с числом остальных мест, а не по одной на каждое |
| jr:197, `assertThat` без проверки | `assertThat(actual, lessThan(0))` из Hamcrest и JUnit 4: сравнение — в матчере |
| jr:266, jr:344, проверки в тестах | `assertTrue("not sent", count >= 1)` и `assertEquals("size on " + i, 1, size)` в JUnit 4: строка первым аргументом — сообщение |
| jr:273, `queryForObject` без обработки | `count(*)`, `nextval`, `current_timestamp`, `insert ... returning`, а также запрос в константе с говорящим именем (`COUNT_PENDING`, `nextValueSql`): строка всегда одна |
| jr:64, `@Scheduled` без блокировки | Задача чистит свой кеш или временные файлы экземпляра; heartbeat; выборка через `FOR UPDATE SKIP LOCKED`; удаление устаревшего (`deleteExpired`, `delete ... where`) — повтор на втором экземпляре ничего не найдет |
| jr:171, `lock()` без `finally` | Метод-обертка `lock()` над замком; захват и освобождение в разных методах; между `lock()` и `unlock()` нет ничего, что может бросить исключение |
| jr:43, утечка `this` | `this::method` и лямбда в стриме и методах коллекций (`forEach`, `anyMatch`, `removeIf`): они выполняются сразу, в том же потоке |
| jr:21, изменение коллекции при обходе | Обходят параметр, а пополняют одноименное поле: `for (String uuid : uuids) this.uuids.add(uuid)` |
| jr:220, jr:324, возможный null | Одноименная переменная из соседнего цикла; прямая проверка `x != null` в том же условии важнее вывода из других веток |
| jr:67, `next()` без `hasNext()` | Проверка `map.isEmpty()` защищает и `map.values().iterator().next()` |
| jr:418, jr:419 и другие правила «в цикле» | Подъем по иерархии: `c = c.getSuperclass()`, `e = e.getCause()`, `node = node.getParent()` — итераций столько, какова глубина, а не объем данных |
| jr:105, потерянная причина | Ловят `NumberFormatException`, `DateTimeParseException`: причина — сама строка, место видно по стеку нового исключения |
| jr:187, в логе только текст | Ожидаемые исходы (`BadCredentialsException`, `AccessDeniedException`, `ValidationException`) и ветка, которая уже разобрала исключение: `if (ex.getCause() instanceof PSQLException ...)` |
| jr:187, в логе только текст | Свое бизнес-исключение, которое в проекте создают только напрямую, а не в `catch` вокруг другой ошибки: `catch (InsufficientFundsException e) { log.warn("...: {}", e.getMessage()); }`. Причины у него нет, текста достаточно. Исключение, которое где-либо создают в `catch`, находкой остается |
| jr:128, неатомарное изменение `volatile` | `this.timer = timer`: справа параметр с именем поля, а не само поле |
| jr:77, пул без предела | Планировщик, которому расписывают только повторяющиеся задачи (`scheduleAtFixedRate`) |
| jr:173, коллекция в бине | Заполняется только при создании: из `static`-блока, конструктора, `@PostConstruct` |
| jr:173, коллекция в бине | Чтения и записи приватного поля экземпляра идут через `synchronized`-методы того же объекта. Проверяются и приватные помощники, включая рекурсивные. При вызове из другого потока, через ссылку на метод или без блокировки предупреждение сохраняется. |
| jr:221, `Boolean` в условии | Поле или параметр с `@Value("${...}")`: без свойства приложение не запустится. `${flag:}` дает null, и находка остается |
| jr:222, приведение без проверки | Проверка через `Hibernate.getClass(o)` и `isInstance`; стратегия, которая сама объявляет свой тип: `Class<Boolean> getType()` |
| jr:135, `@RequestBody` без `@Valid` | Класс библиотеки (`Update` из клиента Telegram), DTO без ограничений, список значений (`List<Long>`), тело запроса в `@FeignClient` |
| jr:111, коллекция во входном DTO | Сущность (`@Entity`, `@JmixEntity`) с `@Email` на полях — это проверка перед сохранением, а не признак запроса |
| jr:275, jr:276, ограничения | `@NotNull` из `org.jetbrains.annotations`, `lombok` и подобных — подсказка для IDE, а не Bean Validation |
| jr:183, регистр без локали | UUID и шестнадцатеричная запись: в них нет букв, которые меняются по-разному в разных языках |
| jr:183, регистр без локали | Результат ни с чем не сверяется (его показывают, сохраняют или возвращают) — уровень INFO. MINOR остается там, где ошибка проявится: результат идет в `equals`, `contains`, `startsWith`, `switch`, в ключ `Map` или в `Enum.valueOf`, в том числе через переменную |
| jr:356, `equals` от Lombok или от предка | Класс в проекте не сравнивают и не кладут в `Set` и ключи `Map` (типичный объект запроса или ответа) — уровень INFO: ошибка в таком `equals` пока ни на что не влияет. Сравнение ищется по всему проекту вместе с тестами: `equals`, `contains`, `assertEquals`, `Set<Тип>`, `Map<Тип, ...>` |
| jr:235, `@Modifying` без `clearAutomatically` | Если путь вызова или границы транзакции неизвестны, уверенность снижается до «подозрение». Когда в общем контексте уже загружена затронутая сущность или её коллекция, предупреждение сохраняется. Обычная вставка и проверенные пути с чистым контекстом исключаются. |
| jr:290, jr:335, jr:336, jr:337, миграции | Уровень понижается до INFO только для отслеживаемых миграций, которые не менялись в Git больше 30 дней. Zond заново проверяет историю при каждом сканировании. Для локальных правок, новых и игнорируемых файлов, а также при недоступной истории сохраняется исходный уровень. На активный дублирующий индекс jr:717 давность миграции не влияет. |
| jr:40, магическое число | Метод работает с `ByteBuf`, `ByteBuffer`, `DataInput` или `DataOutput` (параметр, результат либо локальная переменная): он разбирает или собирает двоичное сообщение. В нем не считаются числа, которые описывают сам формат: код в `case`, маска и сдвиг, длина или код в сравнении, аргумент операции с буфером. Множитель единицы (`speed * 1.852`) и числа в посторонних вызовах остаются находками |
| jr:40, магическое число | Размеры и раскладка окна: `setSize(300, 200)`, `new Dimension(...)`, `new Insets(...)`, `constraints.gridx = 1` и подобные вызовы Swing и AWT |
| jr:40, магическое число | Начальная емкость и размер буфера: `new StringBuilder(250)`, `new ArrayList<>(16)`, `new byte[4096]` (степень двойки от 256) |
| jr:143, пауза в тесте | `time.sleep(100)` у тестовых часов (`MockTime`, `clock`, `timer`): они переводят виртуальное время и поток не останавливают. Находкой остаются `Thread.sleep`, `TimeUnit.SECONDS.sleep` и подобные |
| jr:93, склейка строки для лога | Вызов стоит внутри `if (logger.isDebugEnabled())` или другой проверки уровня (`isTraceEnabled`, `isLoggable`): строка собирается, только когда уровень включен |
| jr:9, непотокобезопасный объект в статическом поле | Тезка из другой библиотеки: файл импортирует `Signature`, `Cipher`, `Mac`, `MessageDigest` или `Matcher` не из `java.*` и `javax.*` (например, `org.springframework.cglib.core.Signature`) |
| jr:35, public static поле без final | Поле помечено `@SuppressFBWarnings` с кодом `MS_...` (`MS_SHOULD_BE_FINAL` и другие): то же замечание SpotBugs уже разобрано, и поле оставлено изменяемым намеренно |
| jr:205, jr:206, неиспользуемый код | Класс назван полным именем в `build.gradle` или `build.gradle.kts` модуля либо проекта: так подключают задачи и плагины из `buildSrc` |
| jr:427, сетевой вызов в цикле | `url.openStream()` и `url.openConnection()`: адрес может вести к файлу или ресурсу из jar — уверенность «вероятно» |
| jr:326, условие всегда истинно | Проверка на `null` параметра с `@NonNull`: аннотация — обещание вызывающих, а не гарантия, и защитную проверку оставляют намеренно — уверенность «подозрение» |
| jr:324, возможный null | Проверка на `null` спрятана в значении другой переменной, и к объекту обращаются только под ее защитой: `JarEntry entry = jar != null ? jar.getJarEntry(name) : null; if (entry != null) { jar.getInputStream(entry); }` |
| jr:286, приведение `long` к `int` | Проверка `> Integer.MAX_VALUE` выше; число дней или часов: `toDays()`, `ChronoUnit.DAYS.between(...)` |
| jr:201, Open Session In View | Приложение без JPA: `spring.datasource.*` есть и у `JdbcTemplate` |
| jr:204, jr:320, секреты в настройках и CI | Число или срок под именем token (`refill-tokens: 60`); `persist-credentials: false`; имя переменной окружения (`server-password: MAVEN_REPO_API_KEY`) |
| jr:302, свойство не читается | Свойства Jmix (`jmix.*`, `main.liquibase.*`) и EclipseLink: их читает фреймворк |
| jr:7, изменяемое поле бина | Запись при запуске: `@EventListener(ApplicationReadyEvent.class)`, `CommandLineRunner.run`, `setApplicationContext` у `*Aware`. Ленивая инициализация `if (x == null) x = ...` — о ней сообщает jr:175 |
| jr:2, вызов `@Transactional`-метода изнутри | Закрытый метод, который вызывают только открытые методы класса с `@Transactional`: транзакция уже открыта |
| jr:14, сравнение ссылок | Обертки `Boolean`: упаковка всегда дает `Boolean.TRUE` либо `Boolean.FALSE`, и ссылки совпадают |
| jr:59, `@Transactional` на static | `@Transactional` стоит на классе, а метод статический: такой метод и не задуман транзакционным |
| jr:151, путь из данных запроса | `SchemaType.resolve(type, name)` и свой метод `resolve(...)`: стоком считается только `resolve` у пути |
| jr:173, коллекция в бине | Бин `@Scope("prototype")`; объект, который заполняет фабричный метод до того, как его кто-то увидит; метод, вызванный при запуске через `this::initForBank` |
| jr:207, SSRF | `new URI(link);` без использования результата — проверка формата, а не обращение по адресу |
| jr:95, заголовок авторизации в логе | `authorizationRequest` (`OAuth2AuthorizationRequest`), `authorizationUri` и подобные — не значение заголовка |
| jr:90, `UPDATE` без `WHERE` в коде | Миграция данных на Java: `CustomTaskChange` в Liquibase, `JavaMigration` во Flyway |
| jr:19, секрет в коде | Значение без букв и цифр: `TOKEN = "."` — разделитель |
| jr:331, jr:332 и другие проверки по миграциям | Колонка с именем-ключевым словом (`KEY VARCHAR(255)`); команда без `;` перед следующим `--changeset`; `addColumn` в файле, путь которого идет раньше файла с `createTable`, — изменение откладывается до создания таблицы |
| jr:290, разрушительная миграция | `DROP TABLE IF EXISTS t` и `CREATE TABLE t` в одном файле — скрипт пересоздает схему (`schema.sql`, дамп тестовой базы); SQL из каталогов `samples`, `fixtures`, `testdata` |
| jr:293, изменение без `WHERE` | `<update>` колонки, добавленной выше в том же changeSet; `DELETE FROM t` перед `INSERT INTO t` в том же файле — справочник загружается заново |
| jr:303, сообщения разных языков | Перевод без ключа, если есть основной `messages.properties`: Spring возьмет текст оттуда. Ключи, которых нет в основном файле, — одна находка уровня MINOR на основной файл |
| jr:63, запрос к БД в цикле | Вызов, после которого цикл кончается (`return`, `break`); `while (true)` с паузой — ожидание, а не перебор; код, который выполняется при запуске |
| jr:105, потерянная причина | Проброс внутри ветки, которая уже разобрала исключение (`if (e.getStatus() == 400)`); `CloneNotSupportedException` и `UnsupportedEncodingException` — невозможные случаи |
| jr:23, `catch (Exception)` | Освобождение ресурсов при остановке: `destroy()`, `close()`, `@PreDestroy` с `shutdownNow()`, `close()` внутри `try` |
| jr:324, возможный null | `reader.peek()` внутри `while (reader.hasNext())`; `x = cond ? null : value`, а ниже `if (cond) continue;` |
| jr:220, значение из `Map.get` | Ключ из `map.keySet()` через переменную; проверка `if (lock != this) throw` |
| jr:49, `toMap` без слияния | Ключ — имя константы перечисления: `Arrays.stream(Type.values())`, `Enum::name` |
| jr:71, `contains` у списка в цикле | Короткий список из литералов: `List.of("<", ">", "=")` |
| jr:24, `Optional.get()` без проверки | `get()` внутри `try`, который ловит `NoSuchElementException` или шире |
| jr:276, ограничения без `@Validated` | Параметр, который метод и так проверяет: `Assert.notNull(id, ...)`, `Objects.requireNonNull(id)` |
| jr:22, пустой `catch` | `NumberFormatException`, `DateTimeParseException`: неразобранное значение пропускают и оставляют значение по умолчанию |
| jr:175, ленивая инициализация | Значение неизменяемого типа (`String`, `Boolean`, числа): два потока вычислят одно и то же |
| jr:27, сравнение `double` | Сравнение с нулем (`x == 0` перед делением): ноль представим точно |
| jr:326, условие всегда истинно | `column.length() != null` у своей записи `Column(Integer length)`: размером строки или коллекции считается только `length()` и `size()` у строк, коллекций и массивов |
| jr:114, разбор числа без обработки | Разбор числа из настроек при запуске (`@Bean`, `@PostConstruct`): неверное значение — ошибка конфигурации, и упасть сразу правильно |
| jr:223, индекс без проверки длины | Строка из `UUID.randomUUID()`: ее длина известна заранее |
| jr:398, `catch` возвращает пустое значение | `InvalidPathException`, `PatternSyntaxException`: «попробовать разобрать» имя пути или шаблон |
| jr:226, `@PathVariable` не из адреса | Имя задано константой: `@PathVariable(PROFILE_ID)` — берется ее значение; константу из другого класса по файлу не узнать, такой параметр не проверяется |
| jr:333, свойство в имени метода репозитория | Свой интерфейс `Dao<T>` с методом `findByFilter`: запрос по имени Spring строит только у наследников `Repository` |
| jr:338, повтор набора Liquibase | Наборы с одним `id` для разных баз (`context="mysql"` и `context="postgresql"`, `dbms`, `labels`): выполнится один из них |
| jr:7, изменяемое поле бина | Сеттер от Lombok, который вызывают только при запуске (из `@PostConstruct` другого бина) либо не вызывают вовсе; сброс поля в `@PreDestroy` и `destroy()`; бин `@StepScope`, `@JobScope`; метод с аннотацией проекта, которая сама помечена `@EventListener(ApplicationReadyEvent.class)` или `@PostConstruct` (`@AfterStartUp`) |
| jr:331, jr:290 и другие проверки по миграциям | SQL из каталогов дампов и старых схем: `*backup*`, `*dump*`, `*sample*`, `*archive*`, `old-*` — их `CREATE TABLE` описывает не текущую схему |
| jr:291, `NOT NULL` без значения по умолчанию | Таблицу создает этот же файл, а колонку добавляет набор для своей базы (`context`, `dbms`) — это одна доработка. В общем журнале без условий находка остается |
| jr:371, jr:398 и другие правила о `catch` | Обработчик, который бросает исключение на каждом пути: `handleDataIntegrityIssues(command, dve)` с `throw` в конце — это проброс |
| jr:324, возможный null | Внутри `for (x : list)` список не пуст: `result = list.isEmpty() ? null : new ArrayList<>()` в цикле не null. Метод, который возвращает null только на пустом аргументе (`if (json == null \|\| json.isEmpty()) return null;`, `s != null ? read(s) : null`), передает пустоту аргумента дальше: о его результате ничего не утверждается |
| jr:301 и другие проверки настроек | Файлы, которые проект называет сам: `--spring.config.name=thingsboard` (в том числе склейкой констант) и `@PropertySource("classpath:recaptcha.properties")` |
| jr:301, свойства нет в настройках | Бин из пакета, который не сканирует ни одно приложение проекта (`@SpringBootApplication`, `@ComponentScan`) и не подключен через `@Import`; системные свойства JVM: `java.io.tmpdir`, `user.home` |
| jr:55, `@Lazy` на зависимости | Цикла нет: зависимость с `@Lazy` не ведет обратно к бину — это отложенное создание, а не обход цикла. В тексте находки — сам цикл |
| jr:105, потерянная причина | `IllegalArgumentException` вокруг одного `Type.valueOf(param)` или `UUID.fromString(id)`; `TimeoutException`; новое исключение о неверном вводе без конструктора с причиной: `throw new ParseException("...", i)`, `NumberFormatException` |
| jr:154, секрет в `toString()` | Поле примитивного или упакованного типа: `boolean hasSecrets`, `Boolean saveCredentials` |
| jr:117, `case` без `break` | Ветка кончается `if/else` или `try/catch`, все пути которых делают `return` или `throw` |
| jr:147, цикл бинов | При `spring.main.allow-circular-references=true` приложение стартует: находка уровня MINOR (о самой настройке говорит jr:395) |
| jr:155, секрет в логе | Константа: `DeviceCredentialsType.ACCESS_TOKEN` — вид секрета, а не его значение |
| jr:21, изменение коллекции при обходе | Конкурентная коллекция (`ConcurrentHashMap`, `CopyOnWriteArrayList`); изменение внутри обратного вызова, который выполнится потом: `createCallback(() -> toRead.remove(id))` |
| jr:268, `@Modifying` | Запрос с `RETURNING` (`OUTPUT` в SQL Server) возвращает строки и выполняется как выборка; удаление по имени метода (`deleteByName`) без `@Query` может возвращать что угодно |
| jr:23, `catch (Exception)` | Исключение отдано обработчику сбоя: `callback.onFailure(e)`, `ctx.tellFailure(msg, e)`, `future.completeExceptionally(e)`; закрытие ресурса со сбоем в логе: `state.close()` |
| jr:47, `submit` без `Future` | Задача сама ловит любое исключение: `submit(() -> { try { ... } catch (Exception e) { log.error(..., e); } })` |
| jr:294, нестабильная версия | `SNAPSHOT` соседнего модуля того же проекта: `org.thingsboard:ui-ngx:${project.version}` |
| jr:188, `{}` и аргументы | Исключение библиотечного типа последним аргументом: `NonTransientDataAccessException dve`, `findMostSpecificException(e)`, `e.getCause()` |
| jr:169, деньги в `double` | Класс с `@Schema` внутри `*Swagger`: он только описывает JSON для OpenAPI |
| jr:221, `Boolean` в условии | Перед условием переменной присвоено значение, которое не бывает null: `active = isActive(ts)` с результатом `boolean`, `flag = a > b` |
| jr:141, тест без проверки | Проверка во вспомогательном методе своего класса или родителя, до трех вызовов вглубь: `processTest(config)` → `verify(...)`; тест, задуманный как «не падает»: `getMenuDoesNotThrow` |
| jr:187, исключение в логе без стека | Исключение целиком отдано своему методу: `logAndPersist("onStop", e)` |
| jr:63 и другие правила о репозиториях | Тип объявлен в коде и импортирован из библиотеки, а не из пакетов проекта: `ClassOrInterfaceDeclaration repository` — имя переменной ничего не говорит |
| jr:204, секрет в настройках | Заглушка вместо значения: `??`, `sk-??`, `sk-****`; зашифрованное значение с любым префиксом шифра: `{cas-cipher}...` |
| jr:19 и другие проверки секретов | Префикс ключа кеша: `LOGIN_QRCODE_TOKEN = "LQT:"`, `"user:session:"` |
| jr:207, SSRF | Адрес только разбирают и проверяют: `URI uri = new URI(state); if (uri.getHost() == null) ...`; узел задан не клиентом, а клиент меняет только путь: `baseUrl + "/async-result/" + taskId` |
| jr:151, путь из данных запроса | От пути берут только имя файла: `new File(path).getName()`; объект запроса выше проверен целиком: `downloadFileDtoValidator.validate(dto)` |
| jr:329, индекс из `indexOf` | Учитывается, по какой ветке выполнение дошло до использования индекса. Например, после `if (!name.contains(".")) { return name; }` вызов `name.substring(0, name.lastIndexOf('.'))` безопасен. Проверка другой строки или другого разделителя не подтверждает успех поиска. |
| jr:38, неиспользуемый импорт | Импорт нужен аннотации пакета в `package-info.java`: `@NullMarked package ...` |
| jr:303, сообщения разных языков | Значение продолжается на следующих строках через `\` - подстановки берутся из всего значения |
| проверки Docker, Compose и Kubernetes; jr:204 и другие проверки настроек | Тестовые стенды: каталоги `test`, `tests`, `javatests`, `it`, `e2e`, `integrationTest`, `testFixtures`, наборы исходников вида `src/internalClusterTest` (`ci/tests/redis/docker-compose.yml`) и каталоги CI `.github`, `.gitlab`, `.circleci` (`.github/workflows/cluster-test/docker-compose-base.yaml`) |
| jr:324, возможный null | `default: return null` в `switch` по параметру - защитная ветка; `if (isBlank(address) \|\| group == null) return null` - пустота нескольких аргументов |
| jr:7 и другие правила о бинах-одиночках | Класс с `@ServerEndpoint`: контейнер WebSocket создает экземпляр на каждое подключение |
| jr:7, изменяемое поле бина; jr:63, запрос к БД в цикле | Метод выполняется только при запуске или остановке: его вызывает `@PostConstruct` другого бина, напрямую или через цепочку (`MasterServer.@PostConstruct -> masterRegistryClient.start() -> registryClient.setStoppable(...)`), `close()` у бина с `AutoCloseable`, `start()` / `stop()` у `Lifecycle`. Метод со ссылкой на него (`this::start`) или с аннотацией фреймворка так не считается; вызовы из тестов не учитываются - в рабочей среде их нет |
| jr:7, флаг цикла | Поле без `volatile`, которое читает условие цикла (`while (flag)`), сбрасывают при остановке (`close()`, `stop()`, `@PreDestroy`): об этом правило сообщает - поток с циклом может не увидеть нового значения |
| jr:63, jr:94 и другие правила «в цикле» | Цикл ожидания: `while` или `do` с паузой при любом условии (`while (WAITING.contains(state)) { sleep(10); ... }`). Цикл обработки событий: `while (runningFlag.get()) { event = queue.take(); ... }` - итерация на каждое событие, а не на элемент коллекции. `while (!queue.isEmpty())` разбирает очередь до конца и остается перебором |
| jr:63, jr:94 и другие правила «в цикле» | Выборка пачками, пока данные не кончатся: `while (true) { batch = dao.query(code, 100); if (isEmpty(batch)) break; ... }` - запрос и запись в лог на каждую пачку, а не на элемент. Цикл по элементам пачки остается перебором |
| jr:63, jr:420 и другие правила «в цикле» | Повтор, а не исключение: функции коллекторов `Collectors.toMap(s -> UUID.randomUUID(), identity())`, `groupingBy`, `mapping` выполняются для каждого элемента, даже внутри цикла событий |
| jr:96, размер связи в цикле | `en.getValue().size()` - значение записи `Map.Entry`, а не связь сущности |
| jr:75, стрим в цикле | Перебор констант перечисления: `for (Type type : Type.values())`, `Arrays.stream(Type.values()).collect(toMap(identity(), type -> list.stream()...))` - их немного, и с данными их не становится больше. `map.values()` остается перебором данных |
| jr:257, null вместо пустой коллекции | `if (source == null) return null;` по параметру: на null метод отвечает null, а кто передал объект, null не получит |
| jr:126, проглоченное прерывание | Поток заканчивает работу в ответ на прерывание: в `run()` или `main()` catch выходит из цикла или метода (`catch (InterruptedException e) { break; }`) либо try - последний оператор метода |
| jr:48, логика по результату putIfAbsent | Ветка для уже лежащего значения только атомарно его обновляет: `count = map.putIfAbsent(id, new AtomicInteger(1)); if (count != null) count.incrementAndGet();` |
| jr:176, поток вручную в бине | Singleton-бин создает поток один раз, когда создается сам: в конструкторе, инициализаторе поля или `@PostConstruct`, и не в цикле. Поток в цикле, в лямбде-обработчике или в prototype-бине остается находкой |
| jr:66, `get(0)` без проверки | Постоянный список с элементами: `static final List<String> SCOPES = List.of("singleton", "application")` |
| jr:66, `get(0)` без проверки | Список пополнен в этом же блоке выше по коду и без условий: `names.add(name); return names.get(0);`, `List<String> pair = List.of(first, second);`. После `clear()`, `remove(...)`, нового присваивания и передачи списка в другой метод находка остается; `addAll(other)` пополнением не считается — другой список может быть пуст |
| jr:66, `get(0)` без проверки | Группа из `Collectors.groupingBy`: `byId.values().stream().map(group -> group.get(0))`, `for (List<Order> group : byId.values())`, `byId.forEach((id, group) -> ...)` — группа появляется в карте вместе с первым элементом. У `partitioningBy` обе части есть всегда, и пустые тоже: там находка остается |
| jr:24, `Optional.get()` без проверки | Элемент стрима после `filter(Optional::isPresent)`, `filter(value -> value.isPresent())` или `filter(value -> !value.isEmpty())`: `cards.stream().filter(Optional::isPresent).map(card -> card.get())`. Между фильтром и лямбдой допустимы только операции, которые не меняют элемент: `sorted`, `distinct`, `limit`, `peek` |
| jr:221, `Boolean` в условии | Параметр лямбды, тип которого в коде не записан: `exists.flatMap(taken -> taken ? ... : ...)` у `Mono<Boolean>`, `force.ifPresent(value -> { if (value) ... })` у `Optional<Boolean>` — null в лямбду не приходит. Параметр с записанным типом `(Boolean flag) -> ...` проверяется как обычно |
| jr:284, `indexOf(...) > 0` | Односимвольный разделитель: `url.indexOf('?') > 0`, `email.indexOf("@") > 0` — перед ним должно что-то стоять |
| jr:182, геттер отдает коллекцию | Поле заполняется только неизменяемой копией: `this.columns = List.copyOf(columns)` |
| jr:40, магическое число | Таблицы данных: массив хотя бы из трех чисел (`{2, 4, 10, 3, 5, 9}` — веса контрольной цифры ИНН) и ячейки с числовыми индексами `gbkFreq[54][125] = 493`. Пара `{300, 700}` — коды, и находка остается |
| jr:42, имена | `static final` изменяемого типа (`Map`, свой объект) в lowerCamelCase — не константа. `public static` без `final` в CONSTANT_CASE не проверяется: о нем говорит jr:35 |
| jr:141, тест без проверки | Проверка в методе другого класса проекта — статическом либо у поля: `JacksonSerializationTest.canonicalSerialization(...)`; помощник `testLookup(...)` у объекта, созданного тут же (`ev.new Scenario().testLookup(...)`), `testExpression(...)` из базового класса библиотеки и библиотечный тестер (`tester.testAllPublicConstructors(...)` у `NullPointerTester` из Guava) — метод сервиса `service.testTran()` и свой помощник без проверок проверкой не считаются; тест с `@Ignore` / `@Disabled`; тест-заготовка во вложенном классе другого теста; комментарий «doesn't throw», «no exception» |
| jr:17, незакрытый ресурс | Метод проекта отдает свое поле: общее соединение менеджера, а не новое |
| jr:24, `Optional.get()` без проверки | `min()`, `max()`, `findFirst()` у стрима коллекции, которую выше проверили на пустоту либо заполнили |
| jr:335, таблица без первичного ключа | Модели ключей Doris и StarRocks (`UNIQUE KEY(...)`, `DUPLICATE KEY`, `AGGREGATE KEY`) и `ENGINE = MergeTree` в ClickHouse |
| jr:297, jr:312 и другие проверки Docker и Compose | Демо-стенды (`examples`, `demo`, `*-demo`, `quickstart`, каталог `docker-compose`, `third-party`) и образы сборки (`compilation`, `.devcontainer`, `build-env`); `.dockerignore` — не Dockerfile |
| jr:63 и другие правила о репозиториях | Свой тип с «репозиторием» в имени, не связанный с хранилищем: репозиторий снапшотов Elasticsearch, `record ProjectRepo`, репозиторий кода Bazel (`label.getRepository()`). Хранилищем тип считается по имени `*Dao`, предку из Spring Data или MyBatis, `@Repository`, `@Query`, импортам JPA, JDBC, jOOQ, клиенту БД в полях, методам запросов (`findById`, `findByEmail`, `save`) либо по реализации, которая так работает (`HibernateAdministrationDAO` у интерфейса, адаптер с полем-репозиторием Spring Data), — так узнается и порт гексагональной архитектуры. `Repository.assertSnapshotMetaThread()` — статический метод типа, а не обращение к бину |
| jr:181, `equals` с другой сигнатурой | Одноименный метод другой формы: `static boolean equals(a, b)`, `String hashCode(int)` — переопределять метод `Object` он и не пытается |
| jr:105, потерянная причина | `throw new InterruptedException()` в `catch`: конструктора с причиной у него нет |
| jr:15, `equals` без `hashCode` | Методы генерируют AutoValue, AutoOneOf, Lombok (`@Data`, `@Value`, `@EqualsAndHashCode`); объявление без тела (`public abstract int hashCode();`) — требование к наследникам, а не реализация без пары |
| jr:126, проглоченное прерывание | Прерывание запомнили и восстанавливают позже: `catch (InterruptedException e) { interrupted = true; }` и `Thread.currentThread().interrupt()` в том же методе |
| jr:43, утечка `this` | `this` в проверке или сообщении: `checkState(ok, "%s", this)`, `log.debug("{}", this)`, `String.valueOf(this)`, `builder.append(this)` |
| jr:260, сравнение с `true` / `false` | Проект пишет отрицание как `foo == false` (так принято в Elasticsearch): таких сравнений не меньше 10 и больше, чем `!`. `== true` остается находкой |
| jr:38, неиспользуемый приватный метод | Метод или поле берут по имени: `lookup.findStatic(DefMath.class, "rsh", type)`, `getDeclaredMethod("x")`, `getDeclaredField("value")` |
| jr:286, приведение `long` к `int` | Предел проверяет `assert` выше: `assert indexIsInt(index); return (int) index` |
| jr:324, jr:325, возможный null; jr:326 | `assert x != null` — обещание автора: null, который возможен только при ложном утверждении, не в счет. Кроме результата разбора чужих данных: `x = JSONUtils.parseObject(json, ...); assert x != null` в рабочей среде, где утверждения выключены, не защищает от неверного ввода. Обращение внутри самого `assert` (`assert byId(shard.allocationId().getId()) == shard`) выполняется только с `-ea`, в тестах, и о нем не сообщается. Проверка `if (x == null)` после такого `assert` — защита на случай выключенных утверждений, и о ней jr:326 не сообщает. `table.shard(i)` в цикле `for (i = 0; i < table.size(); i++)`: null такой метод отдает только за пределами размера того же объекта |
| jr:326 и другие выводы анализа потока | Метод перечисления, который константа переопределяет своим телом (`LOGSDB { boolean isStrictColumnar() { return true; } }`); метод, угаданный по имени среди нескольких одноименных, — о его результате ничего не утверждается |
| jr:14, сравнение ссылок | Сравнение ссылок задумано: `normalized != key`, где `normalized = normalize(key, prefix)`, — «вернул ли метод тот же объект»; `name == name.intern()`; сравнение внутри `assert`. Арифметика с одной стороны (`total == failed + ok`) распаковывает обертки |
| jr:117, `case` без `break` | Накопление хеша по убывающим меткам или комментарий `fallthru`. Последовательные присваивания полям по-прежнему проверяются |
| jr:169, деньги в `double` | Коэффициенты: `indexBalanceFactor`, `RERANK_COST_WEIGHT`. Имена, которые бывают не только о деньгах (`cost`, `balance`, `discount`, `amount`, `sum`, `total`), — находка, только если о деньгах говорит сам файл (цена, валюта, платеж, `BigDecimal`) либо проект: такие слова есть хотя бы в 2% его файлов (в fineract — в 41%, в Elasticsearch — в 0,2%) |
| jr:111, коллекция во входном DTO | Класс сам разбирает себя из потока: конструктор от `StreamInput` или `DataInput`, `writeTo`, `writeExternal`, `readFields` — запросы транспорта Elasticsearch, `Writable` из Hadoop. Bean Validation до них не доходит |
| jr:427, сетевой вызов в цикле | Ответ придет в обработчик: `client.execute(action, request, listener)`, `...rolloverIndex(request, ActionListener.wrap(...))`, `sendAsync`, `enqueue` — цикл его не ждет |
| jr:220, значение может быть null | Стандартные свойства JVM: `System.getProperty("os.name")`, `user.home`, `java.io.tmpdir` заданы всегда |
| jr:266, проверка константы | `assertEquals("Path not empty", 0, path.size())` в JUnit 4: первым идет сообщение, а проверяется `path.size()` |
| jr:205, jr:206, неиспользуемый код | Обработчик JavaFX с параметром-событием (`settingsClicked(ActionEvent event)`): его вызывает разметка FXML (`onAction="#settingsClicked"`). Класс из `META-INF/services`: его создает ServiceLoader. Приложение в каталоге примеров (`activiti-examples`) библиотеку приложением не делает. Открытый класс или метод модуля без своей точки входа (`main`, `@SpringBootApplication`) либо модуля, которым пользуются другие модули проекта (`activiti-engine` со служебным `DbSchemaCreate.main`), — API, которым могут пользоваться снаружи: такая находка получает уверенность «подозрение» |
| jr:40, магическое число | Номер бита (`BitUtil.check(status, 5)`), длина и смещение поля двоичного протокола (`buf.skipBytes(4)`, `buf.readSlice(15)`, `buf.getUnsignedShort(buf.readerIndex() + 4)`), множитель единицы в `*` и `/` (степени десяти, 60, 3600, 24, 1024). `speed * 1.852` остается находкой |
| jr:222, приведение без проверки | Параметр `Object` метода с `@Override`, сигнатуру которого задает фреймворк: `decode(Channel channel, SocketAddress address, Object msg)` в декодере Netty. `equals` после `if (!super.equals(o)) return false;` — родитель уже сравнил классы |
| jr:114, jr:223, разбор числа и индекс без проверки | Метод объявлен `throws Exception` либо его внутри класса вызывают только такие методы: декодер протокола отдает неверный ввод фреймворку |
| jr:36, вывод в консоль | Вывод в `main` и его закрытых статических помощниках (`printUsage()`), команда консольной программы (`@Command` из picocli, `@ShellComponent`) и код примеров (`examples/`): их вывод и есть консоль. `main`, забытый в рабочем классе, не прячет вывод из остальных его методов |
| jr:290, jr:293 и другие проверки по миграциям | Скрипт удаления схемы (`db/drop/activiti.mysql.drop.engine.sql`) — не миграция. Строчный комментарий MySQL `# ...` не склеивается со следующей командой |
| jr:337, индекс без CONCURRENTLY | Скрипт для другой базы, если это видно по пути: `activiti.mysql.upgradestep.sql`, `db/oracle/...` |
| jr:141, тест без проверки | Вызов унаследованного метода у своего обработчика, который проверяет в переопределенных методах: `handler.handle(message)` → `handleMembersViewEvent(...)` с `assertTrue`. Пустой тест с `@Override` — так в подклассе отключают унаследованный тест. Больше десяти пустых тестов в файле на 200 и больше тестов (набор, созданный генератором, — `ClientCompatibilityTest_2_10` в Hazelcast на 985 тестов) — одна находка на файл с их числом. В обычном классе тестов каждая находка своя |
| jr:326 и другие выводы анализа потока | `int version = 0; if (longFormat) version = buf.readUnsignedByte();` — после неизвестного числа переменная может быть любым `int`, а не только 0 и 1, как `boolean` |
| jr:324, значение может быть null | `SystemProperties.getString(KEY, DEFAULT_VALUE)` в Jenkins: метод возвращает `null`, только если `null` передали в запасное значение. В сводке метода запоминаются такие параметры, и при непустом аргументе результат не считается возможным `null` |
| jr:218, одинаковый адрес обработчиков | Адрес контроллера из константы (`@RequestMapping(Constants.A2A.ADMIN_PATH)`, `BASE + "/nodes"`) в Nacos: выражение не вычисляется и не сливается в `/`, а сравнивается как есть — одна и та же константа дает один адрес |
| jr:205, неиспользуемый метод | Веб-метод Stapler (`doCheckUrl`, `doConfigSubmit` в файле, где есть импорт `org.kohsuke.stapler`) и имена из шаблонов модуля (`.jelly`, `.groovy`, `.jsp`, `.html`, `.ftl`, `.vm` в `src/main/resources` и `src/main/webapp`): `${it.hasScript()}` в Jelly вызывает метод по имени |
| jr:88, пул без MDC | Проект сам ничего не кладет в MDC (`MDC.put`, `ThreadContext.put` нигде нет): передавать в потоки пула нечего |
| jr:303, расхождение переводов | Без основного `messages.properties` основным считается `messages_en.properties`: Keycloak и темы берут недостающий перевод из английского |
| jr:266, jr:345, проверка константы и проверки в `catch` | `assertTrue(false)` после вызова, который должен бросить, — старая запись `fail()`; в `catch` она означает «исключения быть не должно» |
| jr:344, переставленные аргументы | Проверяют саму константу: `assertArrayEquals(new String[] {"id"}, Keys.PRIMARY)`, `assertEquals(List.of("a"), Names.DEFAULT)` |
| jr:427, сетевой вызов в цикле | Описание или настройки клиента, а не он сам: `HttpClientDefinition.lookup(...)`, `httpClientConfig.update(...)` в разборе XML Keycloak. Имя должно кончаться на клиента, статический метод класса запросом не считается |
| jr:40, магическое число | Значение по умолчанию элемента аннотации (`int time() default 60`), основание системы счисления (`Integer.parseInt(hex, 16)`, `Character.digit(c, 16)`, `new BigInteger(text, 2)`), величина сдвига (`bits >> 16`) |
| jr:141, тест без проверки | Тестер проекта, созданный тут же: `new SerializationTester(...).runTests()` в Bazel — проверки ищутся в его методах. Тест, который сам падает при нарушенном условии: `if (result.hasError()) throw result.getError().getException()` |
| jr:27, сравнение дробных через `==` | Найдено на исправленных версиях Defects4J (Commons Math, Joda-Time). Сравнение с точно представимой константой (`Double.POSITIVE_INFINITY`, `MAX_VALUE`, `MIN_VALUE`, своя `ZERO`); проверка, что число целое: `longValue == value` при `long longValue = (long) value`, `Math.floor(x) == x`; сравнение полей в `equals(Object)` |
| jr:324, значение может быть null | После `Preconditions.checkState(name != null)`, `Assert.isTrue(...)`, `Validate.isTrue(...)` условие истинно. Для `Node params = isFn ? node.getFirstChild() : null` и `isFn ? params.getNext() : null` учитывается один и тот же флаг. Множество вызовов без проверки не доказывает, что результат всегда заполнен |
| jr:14, сравнение ссылок | Быстрый ответ перед `equals`: `a == b \|\| a.equals(b)`, `if (s1 == s2) return true;` и `s1.equals(s2)` ниже. Строка-метка, которую класс сам кладет как значение: `namespaces.put(prefix, UNKNOWN_NAMESPACE)` и `namespace == UNKNOWN_NAMESPACE` |
| jr:17, ресурс не закрыт | Обертка над буфером в памяти (`new DataOutputStream(new ByteArrayOutputStream())`, `StringWriter`, `ByteArrayInputStream`) и над `System.out` / `System.err`: закрывать нечего, а `System.out` закрывать нельзя |
| jr:15, equals и hashCode | `hashCode` без `equals` у наследника (`FunctionType extends ... JSType`): `equals` объявлен у предка. Без предка это не нарушение договора `HashMap`, а лишний код, и уровень находки — `MINOR` |
| jr:397, разбор значения запроса без обработки | Обработчик JAX-RS: `class DateParseMapper implements ExceptionMapper<DateTimeParseException>` отвечает на ошибку так же, как `@ExceptionHandler` в Spring. Общий `ExceptionMapper<RuntimeException>`, который отдает 500, обработкой не считается |
| jr:449, шаблон из данных клиента | `htmlTemplate.process(model, writer)` у собранного шаблона FreeMarker (`getTemplate(...)`, `new Template(...)`): первым идет модель данных, а не текст шаблона |
| jr:207, SSRF | Адрес из ответа того же API, к которому обращаются: куда загрузить файл, ссылка на следующую страницу. Адрес, сохраненный из запроса в свойство объекта (адрес вебхука), — находка |
| jr:208, данные запроса в логе | `getQueryString()`, `getRequestURI()`, `getRequestURL()` не раскодированы — перевод строки в них бывает только как `%0A`; в значении заголовка сырой CR/LF не пропустит разбор HTTP. `getParameter`, `getPathInfo` раскодированы и проверяются |
| jr:36, вывод в консоль | Файл разбирает аргументы командной строки через Commons CLI, JCommander, jopt-simple или args4j: команда консольной программы (`TopicListSubCommand` в `mqadmin` RocketMQ) |
| jr:452 и другие правила о данных извне | Поиск по ключу клиента у объекта: `externalLoginKeys.get(key)`, `cache.get(id)` возвращают серверный объект, а не данные клиента. `getOrDefault(key, fallback)` несет только `fallback`; `Paths.get(dir, name)` у класса собирает значение из аргументов |
| jr:208 и другие правила о данных извне | Свой метод с именем, как у чтения запроса: `getHeader(mediaType)` в `RestUtil` JeecgBoot собирает `HttpHeaders`. Вызов без получателя читает запрос, только если класс — обертка над запросом (`extends HttpServletRequestWrapper`) |
| jr:19, секрет в коде | Константа, которая секрет описывает, а не хранит: имя кончается словом `CODE`, `MESSAGE`, `HEADER`, `PATTERN`, `ERROR` и подобным — `SECRET_IN_TO_STRING_RULE_CODE = "jr:372"`, `TOKEN_HEADER = "X-Auth-Token"` |
| jr:24, `Optional.get()` без проверки | Проверено производное значение: `address = user.map(...)`, `if (address.isPresent()) user.get()`. `get()` в лямбде собственной цепочки: `user.filter(found -> user.get().isActive())` |
| jr:36, вывод в консоль | Класс консольного интерфейса: пакет `cli`, `console`, `shell`, `terminal` либо имя со словом `Console`, `Cli`, `Terminal`, `SystemOut`, `Stdout` (`MainMenu` в `app.cli`, `ConsolePrinter`, `SystemOutNotificationService`) |
| jr:40, магическое число | Номер группы шаблона: `matcher.group(3)`. Метки `switch`, идущие подряд от нуля или единицы, — номера вариантов (пункты меню); `case 200`, `case 404` остаются находкой. Номер параметра запроса, колонки выборки и ячейки: `statement.setString(3, name)`, `resultSet.getLong(4)`, `row.createCell(5)`. Основание степени: `Math.pow(10, digits)` |
| jr:52, стрим собран в память | `text.lines()` у строки: она уже в памяти. Находкой остается `lines()` у `Reader` и `Files.lines(...)` |
| jr:63, jr:427 и другие правила «в цикле» | Цепочка, которая кончается методом `Optional` (`find(id).map(...).orElse(...)`), возвращается из метода с типом `Optional` или присваивается такой переменной — это не обход коллекции |
| jr:427, HTTP-вызов в цикле | Получатель — результат вызова с аргументами (`describeClient(call).map(...)`), а метод — `map`, `filter`, `orElse`: это `Optional` или стрим, а не объект-клиент |
| jr:72, `count()` вместо `anyMatch` | `count() == 1` и `count() > 1`: «ровно один» и «больше одного» первым совпадением не проверить |
| jr:75, стрим в цикле | Обход константы до 20 значений: `static final Set<String> PREFIXES = Set.of("get", "is", "has")` — с ростом данных она не растет |
| jr:77, очередь пула без предела | Пул создан и остановлен в одном методе (`shutdown()` / `shutdownNow()` либо try-with-resources): в очереди только задачи этого вызова. Пул в поле и `newCachedThreadPool` остаются находкой |
| jr:105, потерянная причина | С исключения сняли обертку: `new IllegalStateException("...", exception.getCause())`, `getTargetException()`, `getRootCause(exception)` — настоящая причина уходит дальше |
| jr:114, разбор числа без обработки | Для целого числа проверяются формат и диапазон. Например, `value.matches("[0-9]{1,9}")` гарантирует диапазон `int`. При `[0-9]+` сохраняется риск переполнения. Учитываются границы длины, первая группа шаблона, основание системы счисления и дополнение строки цифрами. |
| jr:131, вычисление в `orElse` | Чтение готового значения: `names.get(0)`, `DEFAULTS.get(key)`, свойство без глагола в имени (`stage.label()`). `loadDefault()`, `repository.findDefault()` остаются находкой |
| jr:145, слишком много зависимостей | Параметр с `@Value("${...}")` — настройка, а не другой бин. `@Value("#{bean}")` считается зависимостью. То же во всех правилах о зависимостях бинов |
| jr:169, деньги в `double` | Имя кончается на `share` либо содержит `portion`, `fraction`, `proportion`, `probability`: доля, а не сумма. `sharePrice` остается находкой |
| jr:177, кодировка по умолчанию | `new InputStreamReader(System.in)`, `System.out`, `System.err`: у консоли кодировка машины, и UTF-8 сломал бы ввод кириллицы в Windows |
| jr:194, закомментированный код | Объявление члена класса (`// private static final int THREADS = 100;`) внутри метода: стоять там оно не могло — это пример того, что метод разбирает |
| jr:220, возможный `null` | `getParameter(0)`, `getAttribute(index)` с числом: элемент по номеру, а не значение запроса по имени |
| jr:223, `charAt` и `substring` без проверки длины | `name.charAt(0) + name.substring(1)` — одна находка на строку в операторе, а не две. `text.substring(0, matcher.start())`: граница — место совпадения в этой же строке |
| jr:239, шаблон в цикле | `SPACES.matcher(line).replaceAll(" ")`: шаблон уже скомпилирован, строка в аргументе — замена |
| jr:240, тяжелый объект на каждый вызов | `new Yaml()` из SnakeYAML: он не потокобезопасен, и совет хранить его в поле бина был ошибкой |
| jr:242, файл целиком в памяти | `process.getInputStream().readAllBytes()`, поток сокета, `ZipFile`, `Blob`: это не загруженный клиентом файл |
| jr:257, `null` вместо пустой коллекции | В Javadoc после `@return` сказано про `null` («null, если сравнение истинным быть не может»): это описанный договор, как и `@Nullable` |
| jr:286, `long` приводится к `int` | Число элементов коллекции: `long found = items.stream().filter(...).count()`, сумма таких счетчиков. После `flatMap` и после изменения переменной находка остается. Значение уже сравнили с пределом типа `int`: `blob.length() > maxSize ? maxSize : (int) blob.length()`; сравнение с числом (`count > 0`) пределом не считается |
| jr:329, индекс после `indexOf` | Проверка сохранена во флаг (`boolean sorted = orderBy >= 0`), стоит в `filter` выше по цепочке (`filter(line -> line.contains("="))`) либо в левой части `&&` |
| jr:349, нечетность через `% 2 == 1` | Счетчик, который начинается с неотрицательного числа и только растет (`index++`, `+=`): отрицательным он не станет |
| jr:94, логирование в цикле | Запись под флагом «уже выведено»: `if (!printed) { log.info("Cleaning started"); printed = true; }` — она одна на весь обход |
| jr:205, jr:206, неиспользуемый метод и класс | Класс назван полным именем в файле настроек модуля (`xml`, `yml`, `properties`, `spring.factories`): `<customChange class="ru.app.liquibase.NameLoader"/>` в миграции Liquibase, `<bean class="...">`, аппендер в `logback.xml` — его создает фреймворк |
| jr:258, `equals` у возможного `null` | `method.getName().equals("close")`, `type.getSimpleName()`, `file.getName()`: имя у метода, класса, потока и файла есть всегда |
| jr:454, результат обычно проверяют | Мест без результата больше трех: семь вызовов из сорока пяти — уже второй способ вызова, а не недосмотр. Метод с `orElseThrow` или `throw` в теле: `clientService.getByUuid(uuid)` без результата — проверка, что запись есть |
| jr:9, общий `SimpleDateFormat` | `static final SimpleDateFormat FORMAT = new SyncSimpleDateFormat(...)`: своя обертка с синхронизацией — тип с именем на `Sync`, `Synchronized`, `ThreadSafe`, `Concurrent` |
| jr:64, `@Scheduled` без блокировки | Своя аннотация блокировки на методе: `@SingleInstance`, `@DistributedLock`, `@LeaderOnly` — имя со словом `Lock`, `SingleInstance`, `Leader`, `Exclusive`, `Mutex` |
| jr:88, пул без MDC | `new MdcThreadPoolExecutor(...)`, `ContextAwareExecutor`: передача контекста зашита в сам пул |
| jr:96, jr:97, связь элемента цикла | Объект для передачи данных (`cardDto.getSizes()`, `request.getItems()`): связей с базой у него нет. Геттер в единственном числе — `user.getUsername().contains(text)` это `String.contains` |
| jr:144, слишком большой класс | Класс из одних констант, без методов и конструкторов (`RuleCodes`, `ErrorCodes`): он длинный, но обязанность у него одна |
| jr:192, неиспользуемая переменная | Имя кончается на `Ignored` или `Unused` (`handlerIgnored`): автор сам назвал ее ненужной |
| jr:275, ограничение не на том типе | `@NotNull boolean... flags`: это массив `boolean[]`, и он может прийти как `null` |
| jr:407, файл в сущности | `@Lob String srcFilePath`, `documentUrl`, `fileName`: длинная строка с адресом или именем файла, а не его содержимое |
| jr:483, аудит не включен | Сущность с `@JmixEntity`: Jmix заполняет `@CreatedDate` и `@CreatedBy` сам |

## Примеры из открытых проектов

Найдены прогоном на открытых проектах (zaproxy, traccar, halo, conductor, apollo, shopizer, mall, litemall,
eladmin, RuoYi, commons-lang, guava, spring-boot-admin и других, всего 72 проекта вместе с рабочими):

| Правило | Что больше не считается находкой |
|---|---|
| jr:428, блокирующий вызов в реактивном коде | Вызов, результат которого сам `Mono` или `Flux`: его возвращают из реактивного метода, кладут в переменную такого типа, продолжают оператором цепочки (`repository.find(id).switchIfEmpty(...)`) или передают в `then`, `zip`, `concat`. Свой репозиторий на R2DBC или в памяти, клиент на `WebClient` ничего не ждут. `Mono.just(repository.findById(id))` по-прежнему находка |
| jr:218, один адрес у двух обработчиков | Один метод с адресами `{"", "/"}` не спорит сам с собой |
| jr:223, позиция без проверки длины | `text.substring(0, limit)` и `substring(0, Math.min(text.length(), 100))`: начало есть у любой строки. Обращение в `try` с `catch (Exception)` или `catch (IndexOutOfBoundsException)`. `substring(0, text.length() - 1)` и `substring(0, 10)` по-прежнему находки |
| jr:329, результат `indexOf` без проверки | `if ((pos = token.indexOf(":")) < 0) return;` — результат сверили в том же условии, где присвоили |
| jr:220, значение из `Map.get` | То же чтение уже сверили с `null`: `if (map.get(key) == null) { ... } else { value = map.get(key); }`. Ключ взят из `keySet()` этой же карты под другим именем, через приведение или итератор |
| jr:221, распаковка `Boolean` | `if (flag == null) { flag = DEFAULT; }` перед условием; значение из `orElse(false)`, `getOrDefault(key, false)`, `Boolean.parseBoolean(...)`, `equals(...)` |
| jr:66, jr:222 и остальные правила с проверкой выше по коду | Проверка записана вызовом помощника: `Assert.state(child instanceof Map, ...)`, `Preconditions.checkArgument(!list.isEmpty())`, `Asserts.isNotNull(user)`. Ветка, которая кончается вызовом `Asserts.fail(...)`, `throwNotFound(...)` или `rethrow(...)`, — тот же выход, что и `throw` |
| jr:326, условие всегда истинно | `private static final Registry INSTANCE = new Registry()` и проверка `INSTANCE != null` в конструкторе: пока конструктор работает, поле еще не задано |
| jr:258, `equals` у возможного `null` | К значению уже обращались выше по ходу метода (`str.split("_")`, затем `str.equals(...)`): будь оно `null`, исключение возникло бы там. `entry.getKey()` |
| jr:183, смена регистра без локали | Результат сверяют со строками, в которых нет букв `i` и `I`: `"LONG".equals(type.toUpperCase())`, `switch (unit.toLowerCase())` с ветками `"day"` и `"month"`. От языка системы зависят только эти буквы, и исход сравнения в любой локали один |
| jr:120, `switch` без `default` | Ветка есть у каждой константы перечисления. Каждая ветка выходит из метода, а сразу за `switch` стоит `return` или `throw` — он и есть ветка по умолчанию |
| jr:286, сужение `long` до `int` | В методе `hashCode()`; при записи в поле двоичного формата: `buffer.writeIntLE((int) time)`, `output.putShort(...)` |
| jr:180, результат не проверен | `offer` у очереди без предела размера: `PriorityQueue`, `ArrayDeque`, `LinkedList`, `ConcurrentLinkedQueue`, `new LinkedBlockingQueue<>()` без емкости, переменная типа `Queue` или `Deque`. У `ArrayBlockingQueue`, `new LinkedBlockingQueue<>(100)` и параметра типа `BlockingQueue` — по-прежнему находка |
| jr:416, двойной поиск в карте | `if (map.containsKey(key)) { throw ...; }` и ниже `map.put(key, created)`: повтор ключа здесь отказ, а не замена значения |
| jr:151, путь из данных запроса | Путь проверяют: `FileUtil.checkSlip(root, file)`, отказ на `name.contains("..")`, `FilenameUtils.getName(name)`, своя проверка имени (`isIllegalFileName(name)`, `checkAllowDownload(name)`, `validateFilename(name)`) |
| jr:111, коллекция во входном DTO | Класс настроек: с `@ConfigurationProperties` либо с именем на `Properties`, `Config`, `Settings`, `Options`, и вложенные в него классы. Настройки читаются из файла приложения, а не приходят от клиента |
| jr:23, `catch (Exception)` | Находка остается, но с уверенностью «подозрение», когда исключение записано в лог вместе со стеком: ошибка программирования бесследно не пропадет |
| jr:49, `toMap` без слияния | Находка остается, но с уверенностью «подозрение», когда ключ — идентификатор самого объекта, названный по его классу: `SysMenu::getMenuId`, `Order::getOrderUuid` |

Вторая партия с тех же проектов:

| Правило | Что больше не считается находкой |
|---|---|
| jr:324, возможный `null` | Значения, связанные между собой, — см. [«Анализ потока данных»](data-flow.md): хвост списка рядом с головой, значение рядом с именем, буфер рядом с флагом, таймер в `finally` под тем же условием, что и в `try`. Своя проверка с условием в аргументе: `RequestPrecondition.checkArguments(dto != null, "...")`. Ветка, которая кончается `ctxt.reportBadDefinition(...)` из Jackson. Та же цепочка вызовов, уже сверенная с `null`. Обращение в `try` с `catch (NullPointerException)` |
| jr:329, результат `indexOf` без проверки | `if (pos == INDEX_NOT_FOUND) return str;`; ранняя проверка того же искомого: `if (!name.contains(".")) return false;` перед `name.lastIndexOf('.')`. Проверка другого искомого (`wkt.startsWith("POLYGON")` перед `wkt.indexOf(")")`) находку не снимает |
| jr:7, поле бина меняется без синхронизации | Простой сеттер зависимости или настройки (`void setClock(Clock clock) { this.clock = clock; }`), который во время работы никто не вызывает: в тестах и при запуске он безвреден. Метод с `@TestOnly`; `@VisibleForTesting` таким признаком не служит — им помечают и рабочие методы, которым лишь расширили видимость. Закрытый метод без единого вызова (`// only for test use`). Запись под явным замком: `lock.lock(); try { ... } finally { lock.unlock(); }` |
| jr:173, коллекция в бине | Запись под явным замком: `ReentrantLock`, `StampedLock` с `unlock`, `unlockWrite` в `finally` |
| jr:175, ленивая инициализация | Метод запуска (`onApplicationEvent(ApplicationStartedEvent)`, `afterPropertiesSet`); проверка под явным замком |
| jr:77, пул без предела очереди | Пул, которому отдают работу только при запуске — прямо в конструкторе или в методе, который вызывает контейнер: `watcher.submit(this::watchFiles)` в `@PostConstruct`. Это выделенный поток под один вечный цикл. Пул, который отдают другим объектам либо наполняют из закрытого метода по цепочке, проверяется как раньше |
| jr:86, `findAll()` без страниц | Реактивный репозиторий: `Flux` отдает строки потоком. Находка остается, если поток собирают целиком: `collectList()`, `collectMap()`, `block()` |
| jr:63 и другие правила о репозиториях | `Git.cloneRepository().setURI(url)`, `client.createRepository(name)`: действие с хранилищем кода, а не запрос к базе |
| jr:105, причина исключения потеряна | В `catch` пойман отказ поиска по имени или разбора строки: `NoSuchMethodException`, `NoSuchFieldException`, `ClassNotFoundException`, `NoSuchAlgorithmException`, `NoSuchElementException`, `MalformedURLException`, `URISyntaxException`, `PatternSyntaxException`, а также `InterruptedException` — в их стеке одна строка, и новое исключение называет то же самое |
| jr:14, сравнение через `==` | `if (s1 == s2) return 0;` и ниже `s1.compareTo(s2)`, `regionMatches`, `equalsIgnoreCase`: та же ссылка — быстрый ответ, содержимое сравнивают следом. `return this.id == id ? this : new Category(id, ...)`: на разные объекты с равным значением ответом будет лишняя копия, а не ошибка |
| jr:66, `list.get(0)` | Проверка своим методом без объекта, который смотрит в тот же список: `if (!isEmpty()) return references.get(0);` |
| jr:46, ожидание без таймаута | Обертка, которая сама и есть ожидание без предела: `public V get() { return future.get(); }`, `static <T> T join(CompletableFuture<T> future) { return future.join(); }`, `invokeAll(tasks)` у обертки над пулом с тем же методом |
| jr:71, `contains` в цикле | Список собран из аргументов переменной длины: `String... ignored`, затем `new ArrayList<>(Arrays.asList(ignored))` — элементы перечисляют в вызове, их единицы |
| jr:43, утечка `this` | Дерево ресурсов AWS CDK и cdk8s: `new Bucket(this, "files")` в классе-наследнике `Construct`, `Stack` |

| jr:324, возможный `null` | Метод возвращает `null` не при всяком вызове — см. [«Вызванный метод в месте вызова»](#вызванный-метод-в-месте-вызова) |
| jr:213, несколько записей без транзакции | Транзакцию начал метод несколькими вызовами выше: `OrderFacade.@Transactional place()` → `orderService.create()` → `stockService.reserve()`. Раньше смотрели только на прямого вызывающего; теперь цепочка проходится на четыре вызова вверх, и каждая ее ветка должна упираться в транзакционный метод |
| jr:22, пустой `catch` | `catch (InterruptedException e) {}`: об этом месте точнее говорит jr:126, вторая находка на той же строке не нужна |
| jr:24, `Optional.get()` без проверки | На всех путях в переменную положили `Optional.of(...)`: `resource = Optional.of(acquire()); use(resource.get());` |

Находки, которые остались, но получили уверенность «подозрение» (jr:7, jr:10, jr:22, jr:43, jr:80, jr:86, jr:127,
jr:173, jr:175, jr:213), перечислены в разделе [«Уверенность находки»](../usage/reports.md#уверенность-находки).

## Выборочная проверка на 73 проектах

Найдены выборочной проверкой находок: по каждому правилу просмотрены случайные находки на 73 проектах вместе
с кодом вокруг — около ста правил, в первую очередь самые частые и уровня MAJOR и выше. Там, где правило
ошибалось, исправлен не один случай, а весь прием: то, как такой код пишут в промышленных проектах.

| Правило | Что больше не считается находкой |
|---|---|
| jr:23, `catch (Exception)` | Находка остается, только когда исключение потеряно: не записано в лог со стеком, не выброшено дальше и не отдано обработчику сбоя. Раньше записанное в лог оставалось с уверенностью «подозрение» — 680 находок из 1168 |
| jr:148, контроллер отдает сущность | Правило сообщает только о возврате сущности; сущность в теле запроса — дело jr:238, и две находки на одной строке не появляются. Сущность ищется по пакету и импортам, а не по имени: `User` из соседнего модуля — не она |
| jr:238, сущность в теле запроса | Теперь видна и внутри обертки: `@RequestBody List<User>` |
| jr:151, обход каталогов | `resolve(...)` не у пути; аргумент — уже `File`, `Path`, `MultipartFile` или поток; из имени взято только расширение (`getExtension`, `substring(lastIndexOf("."))`); имя очищено в методе, откуда оно пришло, либо в своем помощнике |
| jr:207, запрос по адресу от клиента | Узел задает приложение: `baseUrl + "/users/" + id`, `host + "?q=" + query`. Адрес только разбирают: `new URI(url).getHost()` |
| jr:63, jr:94 и другие правила «в цикле» | Лямбда у `Mono`, `CompletableFuture`, `Single`, `Maybe`, `Uni`, `Try`: значение одно, и выполняется она один раз. `concatMap`, `flatMapSequential`, `switchMap` у `Flux` — наоборот, перебор |
| jr:204, jr:200 и другие правила настроек | Настройки не для работы: `application-local.yml`, `-dev`, `-test`, `-h2`, `-demo`, каталог `dev/`; документ YAML или properties с `spring.config.activate.on-profile: dev`. Профили `docker` и `integration` рабочими считаются по-прежнему |
| jr:19, пароль в коде | Название, а не значение: `ACTION_TOKEN = "token"`, `HEADER_AUTH = "X-Auth-Token"`; шаблон: `{token}`, `%TOKEN%`, `<token>`; `{noop}` с пустым паролем; готовый хеш `{bcrypt}...` |
| jr:269, параметры запроса | `?0` в запросе MongoDB: нумерация с нуля; запрос в виде JSON или Cypher — именованных параметров JPQL в нем нет |
| jr:218, один адрес у двух обработчиков | Отличие в `version`; контроллер под `@Profile` или `@ConditionalOn...`; условие на уровне класса (`params`, `headers`, `consumes`); адрес из константы — сравнивается ее значение, а одноименные константы разных классов не путаются |
| jr:3, `@Transactional` без `rollbackFor` | Проверяемое исключение перехвачено без повторного выброса, перекрыто выходом из `finally` или для него нет пути из известного тела метода. При недоступном теле учитывается контракт `throws` |
| jr:17, незакрытый ресурс | Обертка над потоком, которым владеет try-with-resources либо запрос или ответ сервлета; `ResultSet` оператора, объявленного в try-with-resources |
| jr:324, возможный `null` | Значение присвоено как `условие ? x : null` и используется под тем же условием |
| jr:141, тест без проверок | Проверка передана ссылкой на метод: `forEach(this::assertValid)` |
| jr:155, секрет в логе | Объект аутентификации Spring Security (`...AuthenticationToken`): пароль в его `toString()` скрыт |
| jr:331, jr:332 и другие сверки со схемой | SQL из тестов — не схема, если есть настоящие миграции; имя в кавычках без пробела перед типом (`` `id`INT ``); таблица, которую создают дважды и с разным составом колонок (две базы в одном хранилище, снимки схемы разных версий), со своим кодом не сверяется |
| jr:335, таблица без первичного ключа | Есть уникальный индекс или ограничение на обязательных колонках: строку однозначно определяет он |
| jr:200, `ddl-auto` | База в памяти: `jdbc:h2:mem:`, `hsqldb:mem:`, `derby:memory:` |
| jr:154, секрет в `toString()` | `@ToString(exclude = ...)`, `of = ...`, `onlyExplicitlyIncluded`, `@ToString.Exclude` на поле, свой `toString()` |
| jr:427 и другие правила о вызовах по сети | `close()`, `shutdown()`, `connectionPool()` у клиента — управление им, а не запрос; `getResource(...).openStream()` читает файл приложения |
| jr:135, `@RequestBody` без `@Valid` | Интерфейс HTTP-клиента с `@PostExchange` на методах: тело запроса исходящее |
| jr:159, `@Modifying` без `@Transactional` | Запрос вызывают из транзакции — обычно из `@Transactional`-метода сервиса; в находке назван метод, который вызывает его вне транзакции. Одноименная аннотация Spring Data JDBC и R2DBC транзакции не требует |
| jr:213, несколько записей без транзакции | Записи в разных ветках `if` / `else` либо до и после раннего `return` / `throw`; записи внутри `transactionTemplate.execute(...)`; хранилище без транзакций; транзакция от интерфейса, предка или составной аннотации |
| jr:190, общее исключение | `throws Exception` у метода, который вызывает библиотека (обработчик, слушатель, `@Scheduled`, совет аспекта с `proceed()`): ловить его некому. `throws` навязан: вызван метод, сам объявленный с `throws Exception` (`http.build()`, `callable.call()`, свой метод — о нем своя находка), либо метод пробрасывает переданное ему исключение |
| jr:83, ленивая связь вне транзакции | Нужны улики: переменная — сущность JPA проекта, геттер ведет к ленивой связи-коллекции (`@OneToMany`, `@ManyToMany`, `@ElementCollection` без `EAGER`), запрос ее заранее не подгружает (`@EntityGraph`, `join fetch`), транзакции нет и выше по вызовам. `page.getContent()`, `jobExecution.getStepExecutions()` и объект из хранилища без JPA под правило не попадают |
| jr:302, свойство нигде не читается | Свойство из файла, общего для нескольких независимых частей проекта, нужно хотя бы одной из них |
| jr:345, проверки только в `catch` | В самом `try` после вызова тоже стоит проверка: тест описывает оба исхода |
| jr:479, страница без сортировки | Порядок добавлен следом: `PageRequest.of(page, size).withSort(...)` |
| jr:329, индекс за границей | Проверка стоит вокруг самого поиска: `url.contains("?") ? url.indexOf("?") : url.length()`; проверка спрятана в своем методе из одной строки (`isGeneric(name)` → `name.contains("<")`); верхняя граница индекса неизвестна (`i < data.length` при неизвестной длине) — это не улика |
| jr:24, `Optional.get()` без проверки | `anyMatch(условие)` перед `filter(тем же условием).findFirst().get()` |
| jr:54, `@Async` без имени пула | Исполнитель по умолчанию настроен: `AsyncConfigurer`, бин `taskExecutor`, единственный бин-исполнитель, свойства `spring.task.execution.*` |
| jr:64, `@Scheduled` без блокировки | Блокировку берут вызовом: `lockProvider.lock(...)`, `lockRegistry.obtain(...)`, `executeWithLock(...)`; работает только лидер: `if (!leaderService.isLeader()) return;`; защита в своем методе, который вызывает задача |
| jr:46, ожидание без таймаута | Задача уже завершена: ее отдал `completionService.take()`, она из списка от `invokeAll`, ее дождались строкой выше |
| jr:47, результат `submit` не используется | Задача сама ловит свои ошибки: свой метод с `try` / `catch (Exception)` на весь код, рабочий цикл, каждый проход которого завернут в такой `try` |
| jr:66, первый элемент без проверки | Обращение стоит в `try` с `catch (IndexOutOfBoundsException)` |
| jr:451, HTTP-клиент на каждый вызов | Метод-фабрика, который возвращает клиента: созданное внутри живет вместе с ним |
| jr:26, `new BigDecimal(double)` | Число, которое двоичная дробь хранит точно: `0.00`, `1299.0`, `0.5` |
| jr:153, текст исключения клиенту | Исключение объявлено в проекте: его текст приложение пишет для клиента само — и в `@ExceptionHandler(OrderException.class)`, и в ветке `if (e instanceof OrderException)`. Текст `SQLException` и `IOException` по-прежнему находка |
| jr:428, блокирующий вызов в реактивном коде | `Publisher`, переданный ответу WebFlux: `ServerResponse.noContent().build(posts.deleteById(id))`; `request.exchange()` у `ServerRequest` — доступ к объекту обмена, а не запрос |
| jr:220, jr:324, jr:325, возможный `null` | Проверено не имя, а выражение: `if (Objects.nonNull(event.getMessage())) { handle(event.getMessage()); }` |
| jr:290, удаление данных в миграции | `DROP TABLE vets IF EXISTS` (порядок слов HSQLDB и H2) перед созданием той же таблицы в том же файле |
| jr:188, аргумент без подстановки | Последним аргументом идет исключение, тип которого в коде не записан: `err -> log.error("error", err)`, `signal.failure()`, `Exceptions.unwrap(t)` |
| jr:108, данные в заголовке | Заголовок исходящего запроса (`Authorization`, `X-Api-Key`; вызов у клиента или запроса): значение задает приложение, а не клиент |
| jr:301, свойства нет в настройках | Свойство или его переменная окружения (`instance-id` → `INSTANCE_ID`) названы в docker-compose, манифесте Kubernetes, Dockerfile или файле CI |
| jr:93, склейка строки для лога | Уровни `warn` и `error` вне цикла: они включены всегда, и строка нужна в любом случае; сообщение при запуске приложения |
| jr:177, кодировка по умолчанию | Проект собран под Java 18 и новее: там кодировка по умолчанию всегда UTF-8; `"OK".getBytes()` — латиница кодируется одинаково везде |
| jr:94, запись в лог в цикле | Запись раз на пачку: `while (hasMore) { batch = repository.findNext(...); ...; hasMore = batch.size() == 500; }`; запись, после которой цикл заканчивается (`throw`, `return`, `break`) |
| jr:222, приведение без `instanceof` | Ветку выбирают по объекту `Class`: `if (returnType.equals(long.class)) { (Long) value }` |
| jr:147, цикл бинов | Два одноименных класса в разных пакетах — разные бины: зависимость ищется так, как ее видит сам бин, по импортам и пакету |
| jr:63, jr:94, jr:427 и другие правила «в цикле» | Выборка пачками — цикл, который идет, пока очередная пачка полна или не пуста: условие продолжения считает то, что выбрано в теле (`do { cards = client.load(cursor); ... } while (cards.size() >= LIMIT)`, `while (page.hasNext())`, `hasMore = batch.size() == 500`, `while (start < totalHits)` при `totalHits = result.getTotalHits()`), либо пока ответ отдает курсор следующей пачки (`while (token != null) { response = client.list(token); ...; token = response.nextToken(); }`). Запрос в нем один на пачку. Цикл, который берет по одному элементу (`while (!queue.isEmpty()) { queue.poll(); ... }`, `while ((line = reader.readLine()) != null)`, `tokenizer.nextToken()`), остается перебором |
| jr:533, рефлексия в горячем методе | `getMethods()` и `getFields()` не у класса: `type.getMethods()` у узла дерева разбора, `form.getFields()` у описания формы. Классом объект считается по типу, а если тип неизвестен — по тому, как получен: `X.class`, `getClass()`, `getSuperclass()`, `Class.forName(...)` |
| jr:257, `null` вместо пустой коллекции | Закрытый метод, результат которого проверяют на `null` в каждом месте вызова: `.map(Head::sanitize).filter(Objects::nonNull)`, `rows = load(key); if (rows == null) return;`. Здесь `null` — условный знак «значения нет», о котором знает весь вызывающий код, и забыть проверку некому. Хватает одного вызова без проверки, чтобы находка осталась |
| jr:278, `List` в параметре репозитория | Не значения для `IN (...)`, а данные, у которых порядок и повторы значимы: строки для записи (`batchCreate(List<Card> cards)`, `insertList(List<Relation> rows)`) и позиционные аргументы запроса (`query(String sql, List<Object> args)`). Список идентификаторов (`updateStatus(List<Long> ids, ...)`), `...ByOwnerIn(List<Owner> owners)` и параметр запроса с `in :owners` — по-прежнему находка |
| jr:296, тестовая библиотека в основном коде | `implementation platform("org.junit:junit-bom:6.0.0")`: платформа задает только версии. Библиотекой пользуется основной код модуля-библиотеки — это модуль тестовых утилит (`test-util`, `testkit`), который отдает их тестам других модулей, и убрать зависимость в тесты нельзя. В приложении (модуль с запускаемым классом) находка остается и при таком импорте: обычно он попал в основной код по ошибке |
| jr:326 и правила о `null` | Проверка одного вызова ничего не говорит о следующем, если метод каждый раз отдает новое значение: `reader.readLine()`, `queue.poll()`, `iterator.next()`. После `if (queue.poll() != null)` второй `queue.poll()` снова может вернуть `null`; `peek()` и геттеры при повторе отдают то же самое |

## Вызванный метод в месте вызова

Zond уточняет сводку метода с учётом места вызова. Для проверок `null` он учитывает два источника сведений.

- **Аргументы.** `data(true)` создает список, а `data(false)` может вернуть `null`.

  ```java
  private List<T> data(boolean create) {
      if (data == null && create) {
          data = new ArrayList<>();
      }
      return data;
  }
  ```

  Учитываются константы, диапазоны чисел и сведения о том, может ли аргумент быть `null`.
- **Поля своего объекта.** Проверка в вызывающем методе действует внутри метода того же объекта и класса.

  ```java
  if (legs.isEmpty()) {
      return Location.UNKNOWN;
  }
  return lastLeg().unloadLocation();   // lastLeg() возвращает null, только если legs пуст
  ```

  Переносятся значения полей (`if (cached == null) return 0;`) и проверки по ним (`legs.isEmpty()`). Если между
  проверкой и вызовом объект меняли — присваиванием либо своим методом, который пишет в поля, — проверка
  не действует, и находка остается.

Сведения о полях не переносятся в метод другого объекта. У вложенного и внешнего классов поля разные.
Аннотации результата `@Nullable` и `@NonNull` имеют приоритет над выводом по телу метода.

## Какие потоки доходят до кода

Гонка в поле возможна, только если запись выполняют несколько потоков. Для jr:7, jr:173 и jr:175 Zond идет
по графу вызовов назад — от метода, который пишет в поле, к началу каждой цепочки:

| Начало цепочки | Что это значит |
|---|---|
| Обработчик запроса (`@GetMapping`, JAX-RS), слушатель очереди и событий, `@Scheduled`, `@Async`, совет аспекта, `run()` / `call()` задачи, фильтр и перехватчик, лямбда в `execute` / `submit` / `*Async` / `new Thread(...)` / параллельном стриме | потоков несколько: находка остается как есть |
| `main`, запуск и остановка приложения, `@Bean`, операция JMX (`@ManagedOperation`), команда консоли (`@ShellMethod`, picocli `@Command`), код оконного интерфейса (файл импортирует `javax.swing`, `java.awt`, `javafx`) | поток один |
| Открытый метод без вызовов в проекте, ссылка на метод (`this::load`), лямбда, которую выполнят неизвестно когда | неизвестно: находка остается как есть |

Находка становится подозрением, только если **все** цепочки начинаются в однопоточном коде; в ее тексте об этом
сказано. Одной цепочки от обработчика запроса или одного неизвестного начала достаточно, чтобы находка осталась
в полной силе. Вызовы из тестов не учитываются.

- jr:7: смотрим на методы, которые пишут в поле. Если пишет один поток, запросы значение друг другу
  не перебьют; остается видимость нового значения без `volatile`. Оговорки нет у флага цикла
  (его читает другой поток, даже если пишет один) и у сеттера от Lombok.
- jr:173: смотрим на все методы, которые обращаются к коллекции, а не только на пишущие: `HashMap` портит
  и чтение во время записи.
- jr:175: смотрим на метод с ленивой инициализацией.
