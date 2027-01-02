# Ошибки при обработке запросов и данных

[← Документация Zond](../../README.md#документация)

- [Скрытые отказы и опасный разбор данных](#скрытые-отказы-и-опасный-разбор-данных)
- [Ловушки в выражениях и настройках](#ловушки-в-выражениях-и-настройках)
- [Запрос, который заканчивается ошибкой сервера или тишиной](#запрос-который-заканчивается-ошибкой-сервера-или-тишиной)

## Скрытые отказы и опасный разбор данных

Правила jr:437 – jr:451 и jr:453 – jr:455 ищут ошибки, которые не видны сразу: код компилируется и проходит обычные тесты,
а ломается на больших данных, под нагрузкой, через неделю работы или на присланной строке.

| Правило | Что находит | Уровень |
|---|---|---|
| jr:437 | `split(".")`, `split("\|")`, `replaceAll(".", ...)`: спецсимвол регулярного выражения вместо строки | MAJOR |
| jr:438 | компаратор, который никогда не возвращает 0: `a > b ? 1 : -1` | MAJOR |
| jr:439 | `hashCode()` сущности по `id` с `@GeneratedValue` | MAJOR |
| jr:440 | обращение к потоку, соединению или сессии после `close()` | MAJOR |
| jr:441 | периодическая задача `ScheduledExecutorService` или `Timer` без `catch` | MAJOR |
| jr:442 | два замка, которые методы класса берут в разном порядке | CRITICAL |
| jr:443 | `subscribe()` у `Mono`, `Flux` или RxJava без обработчика ошибки | MAJOR |
| jr:444 | `ByteBuf` из пула Netty, который не освобождают и никуда не передают | MAJOR |
| jr:445 | десериализация, где класс задает присланный текст: default typing в Jackson, `@JsonTypeInfo(use = Id.CLASS)`, SnakeYAML, XStream | CRITICAL |
| jr:446 | распаковка ZIP, GZIP и других архивов целиком без предела размера (zip-бомба) | MAJOR |
| jr:447 | адрес клиента из `X-Forwarded-For` и подобных заголовков | MAJOR |
| jr:448 | регулярное выражение с повтором внутри повтора: `(a+)+`, `(\w+\s?)*` (ReDoS) | MAJOR |
| jr:449 | текст шаблона FreeMarker, Velocity, Thymeleaf или имя представления из данных запроса | CRITICAL |
| jr:450 | `@Mock` без `MockitoExtension`, `verify(mock);` без вызова, `when(...)` у настоящего объекта | MAJOR |
| jr:451 | `RestTemplate`, `HttpClient`, `WebClient`, `OkHttpClient` создаются при каждом вызове метода | MAJOR |
| jr:453 | цикл чтения потока без проверки конца: `read() != 0`, `remaining -= in.read(...)`, `skip()` без проверки нуля | MAJOR |
| jr:454 | результат отброшен, хотя в остальных местах проекта его проверяют | MINOR |
| jr:455 | отброшен результат своего метода без побочных эффектов: вызов ничего не делает | MAJOR |

```java
// jr:437: точка - любой символ, массив всегда пустой
String[] parts = version.split(".");          // -> split("\\.")

// jr:438: равные элементы "больше" друг друга - sort падает с "Comparison method violates its general contract!"
orders.sort((a, b) -> a.getPrice() > b.getPrice() ? 1 : -1);   // -> Comparator.comparing(Order::getPrice)

// jr:441: первое исключение молча отменит все следующие запуски
executor.scheduleAtFixedRate(() -> client.sync(), 0, 1, TimeUnit.MINUTES);

// jr:442: transfer и refund, вызванные одновременно, ждут друг друга вечно
void transfer() { synchronized (from) { synchronized (to) { move(); } } }
void refund()   { synchronized (to)   { synchronized (from) { move(); } } }
```

- **jr:437.** Проверяются `split`, `replaceAll` и `replaceFirst` у строки, аргумент которых - один символ
  `.`, `|`, `$`, `^`, `*`, `+`, `?`, `(`, `[` или `\`. Экранированный символ (`"\\."`), `Pattern.quote(...)` и
  методы, которые понимают разделитель буквально (`StringUtils.split`, `Splitter.on`), не считаются.
- **jr:438.** Метод `compare(a, b)` и `compareTo(other)` с типом `int` и лямбда из двух параметров, которую
  передают в `sort`, `sorted`, `max`, `min`, `thenComparing` или конструктор `TreeSet`, `TreeMap`,
  `PriorityQueue`: находка, если все ее результаты - тернарные операторы и числа без нуля. Ветка с нулем,
  `Integer.compare(...)` и разбор случаев без тернарного оператора не считаются.
- **jr:439.** Сущность с `@Entity`, у которой `hashCode()` берет поле с `@Id` и `@GeneratedValue` (`Objects.hash(id)`,
  `id.hashCode()`, `getId()`). Постоянный хеш (`getClass().hashCode()`) и id, заданный вручную, не меняются
  после `save()`. О `@Data` на сущности сообщает jr:80.
- **jr:440.** `x.close();` отдельным оператором и операция ввода-вывода с `x` в следующих операторах того же
  блока, пока переменной не присвоили новый объект: `read`, `write`, `print`, `flush`, `execute`, `prepare`,
  `commit`, `send`, `next`, `getInputStream`, `getString(...)` у `ResultSet` и подобные. Геттеры итога
  (`getResult()`, `getErrorPath()`, `endpoint()`), `toByteArray()` у `ByteArrayOutputStream` и `close()`
  элемента в построителе XML после закрытия разрешены.
- **jr:441.** `scheduleAtFixedRate` и `scheduleWithFixedDelay` с четырьмя аргументами (`ScheduledExecutorService`)
  и `timer.schedule(new TimerTask() {...}, delay, period)`. Тело задачи должно целиком стоять в `try` с
  `catch (Exception)`, `RuntimeException` или `Throwable`; для `this::poll` и `() -> poll()` смотрится метод
  `poll` своего класса. Перед `try` можно выйти (`if (!enabled) return;`), объявить переменную без вызовов,
  взять замок (`lock.lock()`) и записать в лог; цикл `for` по элементам считается защищенным, если каждая
  его итерация внутри такого `try`. Вызов своего метода, тело которого тоже защищено (`notifyHealth()` после
  `try` в Zabbix-мониторинге), находкой не считается.
  `TaskScheduler` из Spring ошибки ловит сам и не проверяется; задача, тела которой не видно (переменная,
  метод другого класса), находкой не считается.
- **jr:442.** Zond сравнивает порядок захвата мониторов в `synchronized` и явных блокировок
  через `lock()` или `lockInterruptibly()`. Для мониторов учитываются до трёх уровней синхронных
  вызовов вспомогательных методов своего класса, если удалось однозначно определить реализацию.
  Для явных блокировок анализ идёт отдельно по веткам до `unlock()`. Взаимоисключающие ветки
  одного `if` сами по себе не создают вложенности. Проверка пропускает `tryLock()`.
- **jr:443.** Проверяются файлы, которые импортируют `reactor.core.publisher` или `io.reactivex`. `subscribe()`
  без аргументов или только с обработчиком значения у `Mono`, `Flux`, `Flowable`, `Observable`, `Single`,
  `Maybe`, `Completable` - находка. Обработчик ошибки вторым аргументом, `doOnError`, `onErrorResume`,
  `onErrorReturn` выше по цепочке и свой объект-подписчик (`new LoggingSubscriber()`, `subscribe(this)`) не
  считаются.
- **jr:444.** Переменная `ByteBuf` из `alloc().buffer()`, `directBuffer()`, `ioBuffer()`, `compositeBuffer()`,
  `readRetainedSlice(...)`, `retainedDuplicate()`, `Unpooled.directBuffer()`, с которой ничего не происходит:
  ее не освобождают (`release()`, `ReferenceCountUtil.release`), не передают аргументом, не возвращают, не
  кладут в поле и не захватывают лямбдой. `Unpooled.buffer()` в куче пулом не управляется и не проверяется.
- **jr:445.** `enableDefaultTyping` и `activateDefaultTyping` с `LaissezFaireSubTypeValidator` или
  `allowIfBaseType(Object.class)`; `@JsonTypeInfo(use = Id.CLASS | Id.MINIMAL_CLASS)` у поля типа `Object`,
  `Serializable`, `Comparable` (в том числе в `List<Object>`, `Map<String, Object>`). `new Yaml()` без
  `SafeConstructor`, которым читают документ (`load`, `loadAs`, `loadAll`), и `new XStream()` без
  `allowTypes(...)` в файле получают уверенность «подозрение»: в SnakeYAML 2 и XStream 1.4.18 и новее
  опасные классы запрещены по умолчанию.
- **jr:446.** Поток `ZipInputStream`, `GZIPInputStream`, `InflaterInputStream`, `ZipArchiveInputStream`,
  `TarArchiveInputStream`, `zipFile.getInputStream(entry)`, который читают целиком: `readAllBytes()`,
  `transferTo(...)`, `IOUtils.toByteArray(...)`, `IOUtils.copy(...)`, `Files.copy(...)` или циклом
  `while ((n = zis.read(buffer)) > 0)`. Находки нет, если в методе есть предел: имя с `max`, `limit`, `bound`,
  `quota`, `threshold`, проверка `entry.getSize()`, обертка `BoundedInputStream`, счетчик в условии цикла
  (`while (total < size && (n = in.read(...)) != -1)`). Архив из ресурсов приложения (`getResourceAsStream`) и
  данные, которые класс сжал сам (`GZIPOutputStream` того же файла в поле), не проверяются. Тип потока берется
  из объявления переменной. Если в файле нет признаков данных извне (`MultipartFile`, `HttpServletRequest`,
  `@RequestBody`, `@PostMapping`, `URLConnection`, имена с `upload`), находка получает уверенность «подозрение»:
  скорее всего, это свой файл или артефакт сборки.
- **jr:447.** `getHeader("X-Forwarded-For")`, `X-Real-IP`, `X-Client-IP`, `True-Client-IP`, `Forwarded`,
  `Proxy-Client-IP` и подобные. Адрес из заголовка решает, пускать ли клиента (условие или вызов со словами
  `block`, `allow`, `limit`, `rate`, `whitelist`, `attempt`, `lock`, `auth`, `captcha` и другими) - уверенность
  «вероятно»; метод только отдает адрес наружу (`getIpAddr`) - «подозрение»; адрес идет только в лог - не
  находка. Слова сравниваются целиком: `rate` в `generate` не считается.
- **jr:448.** Шаблон из литерала, склейки литералов или константы в `Pattern.compile`, `Pattern.matches`,
  `matches`, `replaceAll`, `replaceFirst`, `split` и в `@Pattern(regexp = ...)`. Находка - группа с
  неограниченным повтором (`*`, `+`, `{n,}`), внутри которой тоже есть неограниченный повтор, а все остальное
  в ней необязательно либо съедается тем же повтором (`.*`, `\S`, `[^...]`). `(\d+\.)+` и `(\s+[A-Za-z]+)*`
  однозначны и не считаются; притяжательные квантификаторы (`++`, `*+`) и атомарные группы `(?>...)` возвратов
  не делают. В `replaceAll`, `replaceFirst` и `split` вложенный повтор в самом конце шаблона без `$`
  (`^([^#]*('[^']*')?)*`) находкой не считается: поиск жадно забирает что может и сразу удается.
- **jr:449.** Как и jr:138 и jr:211, правило прослеживает данные клиента от запроса до места использования.
  Проверяются `new Template(name, new StringReader(text), cfg)` во FreeMarker, `Velocity.evaluate(...)`,
  `getLiteralTemplate`, `createTemplate`, `process`, `render`, `compile` у объекта, чье имя говорит о
  шаблонизаторе (`templateEngine`, `pebble`, `jinjava`, `mustache`, `freemarker`), и строка, которую обработчик
  `@Controller` (не `@RestController` и не `@ResponseBody`) возвращает как имя представления: Thymeleaf
  выполняет выражение `__${...}__` прямо в имени. `"redirect:" + ...` - забота jr:152.
- **jr:450.** `@Mock`, `@Spy`, `@Captor`, `@InjectMocks` в классе, у которого ни у него, ни у предков из проекта
  нет `@ExtendWith(MockitoExtension.class)`, `@MockitoSettings`, `@RunWith(MockitoJUnitRunner.class)`, правила
  `MockitoJUnit.rule()` и вызова `MockitoAnnotations.openMocks` / `initMocks`. Своя аннотация с таким расширением,
  контекст Spring (`@SpringBootTest`, `@WebMvcTest` и другие заполняют `@Mock` сами), предок из библиотеки и
  внешний класс для `@Nested` тоже считаются. Поле, которому значение присваивают в самом классе (например, в
  `setUp`), находкой не считается. `verify(mock);` и `verify(mock, times(2));` отдельным оператором ничего не проверяют;
  проверяется только `Mockito.verify` и `verify`, импортированный из `Mockito` / `BDDMockito`, - `verify` из
  WireMock и свой метод `verify(...)` класса не считаются. `when(order.total())` у переменной, созданной через
  `new` (не `spy(...)`) и больше нигде не переприсвоенной, вызывает настоящий метод.
- **jr:451.** `new RestTemplate()`, `new OkHttpClient()`, `HttpClient.newHttpClient()`, `HttpClients.createDefault()`,
  `WebClient.create(...)`, `RestClient.create()` и `build()` их построителей в обычном методе. Не считаются:
  поле, конструктор, `@Bean`, `@PostConstruct` и код запуска, `main`, метод, который возвращает клиент
  (фабрика), ленивое создание в поле (`if (client == null) client = ...`) и клиент, переданный в конструктор
  другого объекта. Класс с тем же именем из другой библиотеки или проекта (`com.hazelcast.spi.utils.RestClient`)
  тоже не считается: клиентом считается только импорт из Spring, `java.net.http`, Apache HttpClient, OkHttp и
  Vert.x либо класс без импорта. Клиент в `try (... = HttpClients.createDefault())` закрывается и сокетов не
  держит, поэтому такая находка получает уверенность «подозрение». Создание в цикле находит jr:419.
- **jr:453.** Цикл чтения, который не заканчивается на конце потока (CWE-835): по данным Vul4J так присланный
  обрезанный файл вешал разбор в PDFBox и Commons Compress. Находка — `read(...)` или `skip(...)` у
  `InputStream`, `Reader`, `Channel`, `RandomAccessFile` в цикле, где:
  - результат сравнивается только с нулем: `while ((n = in.read(buffer)) != 0)` — конец потока `-1` нулю не равен;
  - результат сразу уменьшает счетчик: `remaining -= in.read(...)`, `toSkip -= in.skip(toSkip)`;
  - результат кладут в переменную и уменьшают ею счетчик, но нигде в цикле не сравнивают с `-1` или нулем
    (для `skip` — с нулем): на конце потока счетчик растет либо стоит на месте.

  `while ((n = in.read(buffer)) > 0)`, `!= -1`, проверка `if (read < 0) throw ...` и `readFully` конец потока
  замечают.
- **jr:454.** Результат отброшен, хотя в остальных местах проекта его используют: у метода хотя бы 5 вызовов, и
  в 80% из них результат кладут в переменную, проверяют в условии, передают дальше или возвращают. Тогда
  оставшиеся вызовы, где он не нужен, скорее всего забытая проверка (`validator.check(order);` без `if`). Методы
  проекта сопоставляются по графу вызовов, методы библиотек — по типу объекта, имени и числу аргументов; если
  тип неизвестен, вызов не учитывается. Сравниваются вызовы по ссылке на узел, а не по тексту: одинаковые
  вызовы в разных файлах — разные вызовы. Не проверяются:
  - методы, ради действия которых результат обычно отбрасывают: `add`, `put`, `remove`, `save`, `send`,
    `submit`, `post...`, `executeUpdate`, атомарные `compareAndSet` и `getAndIncrement`, `from(...)` у JPA
    Criteria;
  - чтение со сдвигом позиции: `read...`, `next...`, `skip...`, любые методы `ByteBuffer` и `ByteBuf`;
  - проверки, которые бросают исключение, а результат возвращают для удобства: `checkNotNull(...)`,
    `requireNonNull(...)`, `validate...`; своя проверка, которая возвращает `boolean`, — проверяется;
  - построители: метод возвращает свой класс или его параметр типа (`AbstractQuery<T>.orderBy(...)`), либо
    результат в проекте берут в основном, чтобы продолжить цепочку (`query.active().list()`);
  - геттеры без аргументов (`user.getRoles();` подгружает ленивую коллекцию Hibernate) и ленивые геттеры
    своего класса (`if (conn == null) conn = open(); return conn;`);
  - значение ветки `case X -> value(...)` в выражении `switch` и тело лямбды-выражения;
  - свои методы без побочных эффектов — о них сообщает jr:455 — и методы, о которых сообщает jr:180
    (`File.delete()`, `tryLock()`).

  На проектах так находится, например, `Context.hasPrivilege(...)` без проверки результата в openmrs (права
  на деле не проверяются) и `matcher.find()` перед `matcher.start()` в OpenRefine.
- **jr:455.** Результат своего метода отброшен, а у метода нет побочных эффектов: он только вычисляет
  значение, и вызов отдельной строкой ничего не делает — `normalize(name);` вместо `name = normalize(name);`,
  `isAllowed(user, order);` без `if`. Что эффектов нет, видно по телу метода: он не пишет в поля и в чужие
  объекты (менять объект, созданный в этом же методе, можно), не бросает исключений, не вызывает ссылок на
  методы и вызывает только такие же свои методы и заведомо читающие методы библиотек — строк, коллекций,
  `Optional`, потоков, `Math`, `Objects`, геттеры. Разбор `parse...`, `fromString`, `decode` бросает исключение
  на плохом значении и считается проверкой. Если метод переопределен в подклассе, переопределение тоже должно
  быть без эффектов. Геттеры не проверяются по той же причине, что в jr:454.

## Ловушки в выражениях и настройках

| Правило | Что находит |
|---|---|
| jr:393 | `(int) Math.random() * n` — приведение к целому раньше умножения, результат всегда ноль |
| jr:394 | результат `compareTo` сравнивается с `1` или `-1` вместо сравнения с нулем |
| jr:395 | настройки, которые прячут ошибки: `enable_lazy_load_no_trans`, `allow-circular-references`, `allow-bean-definition-overriding` |

- **jr:393.** Находка — приведение к `int`, `long`, `short`, `byte`, `char` самого `Math.random()` либо
  `random.nextDouble()` / `nextFloat()` без границ. Произведение в скобках — `(int) (Math.random() * n)` —
  правильная запись. Находка «подтверждена».
- **jr:394.** `compareTo`, `compareToIgnoreCase` и `comparator.compare(a, b)` обязаны вернуть только знак:
  у строк, дат и перечислений это разность, а не единица. Проверяются `== 1`, `== -1`, `!= 1`, `!= -1`;
  в сообщении сказано, чем заменить. Не считаются `BigDecimal`, `BigInteger` и числовые обертки
  (`Integer.compare`, `x.compareTo(y)` для `Integer`, `Long`): они возвращают ровно -1, 0 или 1.
- **jr:395.** Каждая из настроек со значением `true` — отдельная находка:
  `spring.jpa.properties.hibernate.enable_lazy_load_no_trans` (ленивая связь вне транзакции молча
  открывает новое соединение на каждое обращение), `spring.main.allow-circular-references` (бин из цикла
  получает неготовую зависимость), `spring.main.allow-bean-definition-overriding` (бин с тем же именем
  молча заменяет другой). Настройки тестов и профилей разработки не считаются: подмена бинов там —
  обычный прием.

## Запрос, который заканчивается ошибкой сервера или тишиной

| Правило | Что находит |
|---|---|
| jr:397 | перечисление, UUID или дата разбираются из данных запроса без обработки ошибки |
| jr:398 | `catch`, который вместо ошибки возвращает `null`, пустой `Optional` или пустую коллекцию |
| jr:399 | необязательный параметр запроса (`required = false`) с типом-примитивом |
| jr:400 | событие для `@TransactionalEventListener` публикуется вне транзакции |

- **jr:397.** Проверяются `Status.valueOf(text)`, `Enum.valueOf(Status.class, text)`, `UUID.fromString(text)`
  и `parse(text)` у `LocalDate`, `LocalDateTime`, `Instant` и других типов `java.time`. Находка есть, только
  когда строка пришла из запроса: это отслеживается через переменные, геттеры и вызовы методов, как у правил
  о данных извне. Числа проверяет jr:114. Правило молчит, если ошибку уже ждут:
  разбор стоит в `try` с подходящим `catch`; в проекте есть `@ExceptionHandler` для
  `IllegalArgumentException` (для дат — `DateTimeParseException`); значение проверено заранее —
  `EnumUtils.isValidEnum`, перебор `Status.values()`, `@Pattern` на поле запроса либо вызов проверки
  (`validator.validate(request)`, `verify...`, `check...`) перед разбором. Проверка должна стоять на каждом
  пути к разбору: если один обработчик проверяет запрос, а другой передает его в тот же преобразователь
  без проверки, находка остается.
- **jr:398.** Сбой становится неотличим от ответа «ничего нет». Не считаются: `catch (Exception)` — его
  показывает jr:23; исключения «не нашлось» (`...NotFound...`, `NoResult...`, `NoSuchElement...`) и
  «не разобралось» (`NumberFormatException`, `DateTimeParseException`, `IllegalArgumentException`) — там
  пустое значение и есть правильный ответ; `catch` с пробросом; метод с `@Nullable`; `return false` —
  признак успеха вызывающий код проверяет сам; настоящее значение по умолчанию (`Config.defaults()`).
- **jr:399.** Проверяются `@RequestParam`, `@RequestHeader`, `@CookieValue`, `@PathVariable` и подобные.
  С `defaultValue` и с типом-оберткой (`Integer`, `Boolean`) параметр `null` переживает. Находка
  «подтверждена».
- **jr:400.** Слушатель с `@TransactionalEventListener` без активной транзакции не вызывается, и ошибки при
  этом нет. Тип события берется из параметра слушателя, место публикации — `publishEvent(new OrderPaid(...))`
  или `publishEvent(event)`; наследник события попадает к тому же слушателю. Транзакция считается открытой,
  если `@Transactional` стоит на методе с публикацией или на одном из тех, кто его вызывает
  (`max-call-depth`), либо публикация идет внутри `transactionTemplate.execute(...)`. Слушатель
  с `fallbackExecution = true` и обычный `@EventListener` транзакции не ждут.
