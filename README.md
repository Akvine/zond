# Zond

Zond — статический анализатор Java-проектов с 1 316 правилами. Работает локально, без подключения к БД.
Проверяет Java-код, конфигурацию Spring, SQL и JPQL, миграции БД, MongoDB, Cassandra,
OpenAPI, Protobuf, файлы сборки, Docker, Kubernetes, CI и настройки логирования.
Результаты доступны в консоли и в форматах TXT, Excel, HTML, Markdown и SARIF.

## Быстрый старт

Для сборки и запуска нужен **JDK 21**. Соберите приложение из корня репозитория.

- Windows (PowerShell) — `.\gradlew.bat bootJar`
- Linux и macOS — `sh ./gradlew bootJar`

Замените `../shop` на путь к своему проекту и запустите проверку.

```sh
java -jar build/libs/zond-0.0.1-SNAPSHOT.jar --path=../shop --report=reports/shop.html
```

Откройте `reports/shop.html` в браузере. В режиме проверки код завершения `0` означает, что в отчёте нет
замечаний, `1` — есть замечания, `2` — Zond сообщил об ошибке запуска проверки.

При запуске из корня Zond читает [app.properties](app.properties). В этом файле проверка тестов отключена.
Чтобы включить её, добавьте `--skip-tests=false`. Для консольного меню запустите JAR без аргументов,
для веб-интерфейса — с `--ui`.

## Документация

Команды в руководствах выполняются из корня Zond. Пути в `--path` и `--report` можно заменить своими.

### Запуск и настройка

- [Сборка, консольное меню и веб-интерфейс](docs/usage/start.md) · [Аргументы командной строки](docs/usage/start.md#аргументы-командной-строки)
- [Проверка ветки Git или рабочей копии](docs/usage/changes.md) · [Сравнение файлов без Git](docs/usage/changes.md#без-git-по-хешам-файлов)
- [Настройки сканирования](docs/usage/settings.md) · [Файл app.properties](app.properties) · [Профили Spring](docs/usage/settings.md#профили-проверяемого-spring-приложения)
- [Исключение путей](docs/usage/settings.md#исключение-путей) · [Как скрыть находку](docs/usage/settings.md#как-скрыть-находку) · [Настройка правил](docs/usage/settings.md#настройка-отдельных-правил)
- [Отчёты и уверенность находок](docs/usage/reports.md) · [Путь ошибки](docs/deep-analysis.md#путь-ошибки) · [Сравнение результатов](docs/deep-analysis.md#сравнение-результатов)
- [Время работы, память и параллельное сканирование](docs/usage/performance.md) · [Статистика по правилам](docs/usage/performance.md#статистика-по-правилам)

### Что проверяет Zond

В [справочнике правил](docs/rules/catalog.md) найдите проверку по коду или названию.
Для каждого правила есть пример с предупреждением и контрольный вариант без него.

- [Java-код и тесты](docs/rules/java.md) · [Цикломатическая сложность](docs/rules/java.md#цикломатическая-сложность)
- [Spring и Jmix](docs/rules/spring.md) · [66 проверок enterprise-приложений, jr:566–631](docs/enterprise-rules.md)
- [Конфигурация и файлы инфраструктуры](docs/rules/files.md) · [Сверка ключей конфигурации](docs/rules/files.md#сверка-ключей-конфигурации)
- [SQL, JPQL, миграции и целостность данных](docs/rules/database.md) · [Динамические запросы](docs/rules/database.md#динамические-sql-и-jpql)
- [Чувствительные данные, доступ и развёртывание](docs/rules/security.md)
- [Многопоточность и очереди сообщений](docs/rules/concurrency.md)
- [Ошибки при обработке запросов и данных](docs/rules/errors.md)

#### Производительность проверяемого приложения

- [Стоимость алгоритмов, переборы и повторные вычисления](docs/rules/algorithms.md)
- [Коллекции, стримы и пагинация](docs/rules/collections.md)
- [Память, кеши и обработка больших файлов](docs/rules/memory.md)
- [Запросы к БД, сеть и ввод-вывод](docs/rules/io.md) · [Привязка планов PostgreSQL к коду](docs/query-plans.md)

### Как устроен анализ

- [Контекст проекта, модули и исходники тестов](docs/analysis/project.md) · [Примеры устранённых ложных срабатываний](docs/analysis/cases.md)
- [Разрешение типов и зависимостей](docs/analysis/types.md) · [Импорт classpath сборки](docs/analysis/types.md#импорт-classpath-сборки)
- [Анализ хода выполнения](docs/analysis/execution.md) · [Мёртвый код и точки входа](docs/context-analysis.md#мёртвый-код-и-точки-входа)
- [Поток данных и связи между методами](docs/analysis/data-flow.md) · [Проверка условий пути через SMT](docs/analysis/data-flow.md#проверка-условий-пути-через-smt)
- [Анализ путей, Spring, JPA и многопоточность, jr:633–645](docs/deep-analysis.md)
- [Возможности и ограничения анализа по 45 направлениям, jr:646–666](docs/analysis-matrix.md)
- [Как контекст влияет на стоимость, достижимость и достоверность](docs/context-analysis.md)

### Разработка и проверка точности

- [Устройство проекта](docs/development/rules.md) · [Как добавить своё правило](docs/development/rules.md#как-добавить-свое-правило)
- [Регрессионные тесты и эталонные наборы](docs/development/testing.md)
- [Измерение точности и калибровка правил](docs/accuracy.md) · [Контроль регрессий в CI](docs/accuracy.md#контроль-регрессий-в-ci)
