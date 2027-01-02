# Устройство Zond и разработка правил

[← Документация Zond](../../README.md#документация)

- [Устройство проекта](#устройство-проекта)
- [Как добавить свое правило](#как-добавить-свое-правило)

## Устройство проекта

```
src/main/java/ru/akvine/zond
├── cli         меню, выбор папки, разбор аргументов, сохранение настроек
├── concurrent  распределение задач и отмена параллельной работы
├── config      чтение app.properties: общие настройки и настройки правил
├── enums       уровни, типы проблем, форматы отчета
├── loaders     загрузка Java-файлов, файлов настроек и прочих текстовых файлов, решатель типов
├── parsers     разбор YAML и XML с номерами строк
├── models      находка, результат сканирования, параметры запуска
├── printers    консоль, TXT, Excel, HTML, Markdown, SARIF, статистика и список правил
├── rules       интерфейсы правил, базовые классы, коды правил
│   ├── bugs          проверки ошибок в коде
│   ├── codesmell     правила с типом «качество кода»
│   ├── concurrency   ... «ошибки параллелизма»
│   ├── datetime      ... «дата и время»
│   ├── exceptions    ... «исключения»
│   ├── logical       ... «логические ошибки»
│   ├── performance   ... «производительность»
│   ├── resources     ... «ресурсы»
│   ├── security      ... «безопасность»
│   ├── streams       ... «стримы»
│   ├── files         разбор файлов помимо Java: SQL и Liquibase, pom.xml и build.gradle, Dockerfile,
│   │                 docker-compose, Kubernetes, CI, настройки логирования
│   ├── flow          анализ потока данных: интерпретатор, состояние, сводки методов
│   └── support       помощники правил: типы, граф вызовов, аннотации, Lombok, бины Spring, сущности JPA
├── services    план проверок, профили Spring, фильтрация находок, метрики, отчёт по правилам
└── ui          страница в браузере: локальный сервер, разметка страницы, ход проверки для нее
```

## Как добавить свое правило

Правило — это Spring-бин, реализующий интерфейс `Rule`. Регистрировать его нигде не нужно: сканер
получает все такие бины сам.

**1. Выберите свободный код** в [RuleCodes.java](../../src/main/java/ru/akvine/zond/rules/RuleCodes.java).
В текущем каталоге заняты номера с 1 по 1316. Ниже `jr:1317` служит примером. Перед добавлением
убедитесь, что этот номер ещё свободен.

```java
public static final String THREAD_STOP_RULE_CODE = "jr:1317";
```

**2. Напишите класс** в подпакете `ru.akvine.zond.rules`, который отвечает типу проблемы: правило с
`ErrorType.CONCURRENCY` кладется в `rules.concurrency`, с `ErrorType.SECURITY` — в `rules.security` и так далее
(см. [Устройство проекта](#устройство-проекта)). Проще всего унаследоваться от `AbstractRule`:
он дает имя правила, сборку находки (`violation(...)`) и чтение порогов.

```java
@Component
public class ThreadStopRule extends AbstractRule {
    private static final String STOP = "stop";
    private static final Set<String> THREAD_TYPES = Set.of("Thread");

    @Override
    public String code() {
        return RuleCodes.THREAD_STOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет остановку потока через Thread.stop()";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> STOP.equals(call.getNameAsString()) && call.getArguments().isEmpty())
                // По типу, а если тип определить не удалось - по имени объекта
                .filter(call -> call.getScope()
                        .filter(scope -> LocalTypes.isAnyOf(scope, THREAD_TYPES,
                                () -> scope.toString().toLowerCase().contains("thread")))
                        .isPresent())
                .map(call -> violation(sourceFile, call,
                        "Thread.stop() обрывает поток в произвольном месте и оставляет данные"
                                + " в несогласованном состоянии; используйте interrupt()"))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CONCURRENCY;
    }
}
```

`sourceFile.unit()` — синтаксическое дерево файла из библиотеки [JavaParser](https://javaparser.org/).

**3. Выберите вид правила**, если проверка по одному файлу не подходит:

| Что проверяется | Что реализовать |
|---|---|
| Один Java-файл | `Rule` (через `AbstractRule`), метод `check(SourceFile)` |
| Проект целиком: связи между классами из разных файлов | `ProjectRule`, метод `checkProject(List<SourceFile>)` |
| Файл настроек `application.properties` / `.yml` | `ConfigRule` (через `AbstractConfigRule`), метод `checkConfig(ConfigFile)` |
| Миграции, файлы сборки, Docker, Kubernetes, CI, настройки логирования, `messages*.properties` либо все сразу: код, настройки и эти файлы | `ContextRule` (через `AbstractContextRule`), метод `checkContext(ScanContext)` |

**4. Используйте общие индексы.** Для чтения узлов одного типа вызывайте
`sourceFile.nodesOf(...)`. Правила получают один неизменяемый список в порядке обхода дерева.
Если нужно удалить элементы или отсортировать их на месте, `sourceFile.findAll(...)` вернёт
отдельную изменяемую копию списка. Сами узлы общие, менять их нельзя.

`ScanContext` хранит неизменяемые списки файлов. Для получения схемы текущего модуля
вызывайте `DbSchema.of(context)`, для учёта давности миграций — `MigrationHistory.soften(context, violations)`.
Оба метода используют индексы текущего сканирования. При обновлении собственных правил учтите,
что `ScanContext` теперь обычный финальный класс. Конструкторы и методы доступа сохранены,
разбор через шаблоны `record` больше не поддерживается.

`RuleEvaluator` выбирает область проверки, а `RuleExecutor` собирает результаты в порядке каталога.
Разбор исходников и проверка правил используют `ParallelWork`. Каждый поток получает свой обработчик
и берёт очередной свободный индекс. При ошибке сканер прерывает оставшуюся работу и ждёт
завершения обработчиков.

Индексы и считанные значения ресурсов живут в пределах одного запуска. Когда последний
параллельный вызов `Scanner.scan` завершается, `ParserSession` очищает общий кеш
`JavaParserFacade` в JVM. В JavaParser 3.27 этот кеш через решатель типов удерживает
деревья завершённых проверок. Если приложение использует загрузчик отдельно от `Scanner`,
вызов `ParserSession.run(...)` должен охватывать и загрузку, и работу с типами.

В исходниках и тестах указывайте типы переменных и модификаторы доступа явно. Для ветвей
и циклов обязательны фигурные скобки. Эти требования проверяет `JavaStyleTest`.
Строки с примерами анализируемого кода проверка стиля не меняет.

В пакете `rules.support` есть готовые помощники для разбора дерева.

| Помощник | Для чего |
|---|---|
| `LocalTypes` | тип выражения (`typeOf`), проверка на библиотечный тип (`isAnyOf`), поиск объявления переменной |
| `Types` | разрешение типов: предки, аннотации класса, тип из JDK или из проекта |
| `ElementTypes` | тип элемента по объявлению коллекции — для параметра лямбды и переменной `var` цикла for-each; `passedBy` — операции стрима, через которые элемент дошел до лямбды, `collectionOf` — коллекция, с которой начат перебор |
| `MethodCalls` | вызов вида `Type.method(...)`, имя получателя вызова |
| `Annotations`, `TransactionalAnnotations` | аннотации на классах и методах вместе с составными аннотациями проекта; транзакция метода с учетом интерфейса и предков |
| `ProjectDeclarations` (пакет `loaders`) | объявление типа по имени, как его видит файл: по импортам и пакету; предки класса; аннотации, которые несет составная |
| `Branches` | могут ли два места выполниться за один вызов метода |
| `ExceptionKinds` | проверяемое исключение или нет |
| `PerSources` | индекс для отдельной части проекта. Во время сканирования его хранит `AnalysisRun`. Новый запуск создаёт независимые индексы даже для тех же путей |
| `SpringBeans`, `Repositories`, `Loggers`, `JpaEntities` | бины, репозитории, логгеры, сущности |
| `Loops`, `StreamChains`, `Nodes` | циклы, цепочки стримов, обход дерева |
| `Lombok` | код, который Lombok создаст при компиляции: геттеры, сеттеры, builder, поле `log` |
| `CallGraph`, `CallChains` | кто кого вызывает в проекте; поиск операции в вызываемых методах |
| `HotMethods` | вызывается ли метод на каждом элементе данных: из цикла, из лямбды стрима, ссылкой на метод |
| `DataValues` | число из данных — элемент коллекции, разобранная строка, число из потока — и проверено ли оно на верхнюю границу |
| `TransactionScopes`, `JdbcBatches` | выполняется ли код в транзакции — своей или открытой выше по вызовам; пакетная запись через JDBC |
| `Taint` | доходят ли до выражения данные запроса — через переменные и вызовы между классами |
| `Guards` | стоит ли проверка (`isEmpty()`, `isPresent()`) на пути выполнения к использованию |
| `TestClasses` | находится ли код в тестовом классе |

**5. Сделайте порог настраиваемым**, если он есть. Объявите параметр, верните его из `parameters()`
и читайте через `value(...)` — после этого он задается в `app.properties` и виден в списке правил:

```java
private static final RuleParameter MAX_LINES =
        new RuleParameter("max-lines", 50, "Допустимое число строк в методе");

@Override
public List<RuleParameter> parameters() {
    return List.of(MAX_LINES);
}

// в check(...): if (lines > value(MAX_LINES)) { ... }
```

**6. Напишите тест.** `RuleTests.lines` возвращает номера строк, на которых правило нашло проблемы:

```java
public class ThreadStopRuleTest {
    private final ThreadStopRule rule = new ThreadStopRule();

    @Test
    public void findsThreadStop() {
        assertThat(RuleTests.lines(rule, """
                class Sample {
                    void run(Thread worker, Timer timer) {
                        worker.stop();
                        worker.interrupt();
                        timer.stop();
                    }
                }
                """)).containsExactly(3);
    }
}
```

Если правилу нужны типы из других файлов, смотрите `TypeAwareRulesTest`: там код загружается так же,
как при настоящем сканировании.

**7. Добавьте пару примеров** в [реестр](../../src/test/java/ru/akvine/zond/rules/examples/RuleExamples.java).
Для каждого кода нужен один пример с находкой и один без неё. Их проверяет `RuleExamplesPrecisionTest`,
а задача [`ruleExamplesReport`](../rules/catalog.md) формирует справочник.

**8. Запустите сборку.** `RuleCatalogConsistencyTest` проверит новое правило вместе с остальными:
код уникален и объявлен в `RuleCodes`, есть описание, уровень и тип, на классе стоит `@Component`.

После сборки стоит прогнать приложение на настоящем проекте и просмотреть находки: ложные срабатывания
на тестовых примерах обычно не видны.
