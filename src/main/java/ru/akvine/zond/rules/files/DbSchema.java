package ru.akvine.zond.rules.files;

import com.github.javaparser.ast.Node;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.SqlLexer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Схема базы данных, какой она получается после всех миграций проекта: таблицы, их колонки, первичные ключи,
 * уникальные ограничения и индексы.
 * Миграции (SQL и журналы Liquibase) применяются по порядку имен файлов. Разбор намеренно терпимый:
 * команда, которую понять не удалось, пропускается, а таблица с неизвестным составом помечается как неясная.
 */
public final class DbSchema {
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Pattern LEADING_ZEROS = Pattern.compile("^0+(?=\\d)");
    private static final Pattern NAME_QUOTES = Pattern.compile("[\"`\\[\\]]");
    private static final int FLAGS = Pattern.CASE_INSENSITIVE;

    private static final Pattern CREATE_TABLE = Pattern.compile(
            "^create\\s+((?:global\\s+|local\\s+)?(?:temporary|temp)\\s+|unlogged\\s+)?table\\s+"
                    + "(?:if\\s+not\\s+exists\\s+)?([^\\s(]+)\\s*(.*)$", FLAGS);
    private static final Pattern ALTER_TABLE = Pattern.compile(
            "^alter\\s+table\\s+(?:if\\s+exists\\s+)?(?:only\\s+)?(\\S+)\\s+(.*)$", FLAGS);
    private static final Pattern DROP_TABLE = Pattern.compile(
            "^drop\\s+table\\s+(?:if\\s+exists\\s+)?(.+?)(?:\\s+(?:cascade|restrict))?$", FLAGS);
    private static final Pattern RENAME_TABLE = Pattern.compile("^rename\\s+table\\s+(\\S+)\\s+to\\s+(\\S+)$", FLAGS);
    // create [unique] [bitmap] index [concurrently] [if not exists] [имя] on [only] таблица [using btree] (колонки)
    private static final Pattern CREATE_INDEX = Pattern.compile(
            "^create\\s+(unique\\s+)?(?:(?!index\\b)\\w+\\s+)?index\\s+(?:concurrently\\s+)?(?:if\\s+not\\s+exists\\s+)?"
                    + "(?:(?!on\\s)(\\S+)\\s+)?on\\s+(?:only\\s+)?([^\\s(]+)\\s*(?:using\\s+\\w+\\s*)?(\\(.*)$", FLAGS);
    // index idx_name (a, b), key idx_name (a) - обычный индекс, объявленный вместе с таблицей либо в alter table ... add
    private static final Pattern FILTERED_INDEX = Pattern.compile("\\bwhere\\b", FLAGS);
    private static final int INDEX_UNIQUE = 1;
    private static final int INDEX_NAME = 2;
    private static final int INDEX_TABLE = 3;
    private static final int INDEX_COLUMNS = 4;
    private static final Pattern PLAIN_INDEX = Pattern.compile(
            "^(?:add\\s+)?(?:index|key)\\s+(?:(?!\\()([\\w\"`]+)\\s*)?\\(([^)]*)\\)", FLAGS);
    // drop index [concurrently] [if exists] имя [on таблица]
    private static final Pattern DROP_INDEX = Pattern.compile(
            "^drop\\s+index\\s+(?:concurrently\\s+)?(?:if\\s+exists\\s+)?(\\S+?)(?:\\s+on\\s+(\\S+))?"
                    + "(?:\\s+(?:cascade|restrict))?$", FLAGS);
    private static final Pattern DROP_CONSTRAINT = Pattern.compile(
            "^drop\\s+(?:constraint|index|key|foreign\\s+key)\\s+(?:if\\s+exists\\s+)?(\\S+).*$", FLAGS);
    private static final Pattern CONSTRAINT_NAME = Pattern.compile("\\bconstraint\\s+(\\S+)\\s+(?:unique|primary)\\b", FLAGS);
    private static final String UNKNOWN_TABLE = "";
    // unique (a, b), unique key uq_name (a), primary key (a, b) - отдельным ограничением таблицы
    private static final Pattern UNIQUE_KEY = Pattern.compile(
            "\\b(?:unique(?:\\s+(?:key|index))?(?:\\s+(?!key\\b|index\\b)[\\w\"`]+)?|primary\\s+key)\\s*\\(([^)]*)\\)", FLAGS);
    private static final Pattern UNIQUE = Pattern.compile("\\bunique\\b", FLAGS);
    private static final String NAME_OPENINGS = "`\"[";
    private static final String NAME_CLOSINGS = "`\"]";
    private static final Pattern IDENTIFIER = Pattern.compile("[\\w\"`]+");
    private static final String COLUMNS_DELIMITER = ",";

    private static final Pattern CONSTRAINT_START = Pattern.compile(
            "^(constraint|primary|foreign|unique|check|index|key|exclude|like)\\b.*", FLAGS);
    private static final Pattern COPIED_COLUMNS = Pattern.compile("^(like\\s+|inherits\\s*\\(|as\\s+select\\b)", FLAGS);
    private static final Pattern COLUMN_TYPE = Pattern.compile("(varchar2?|nvarchar2?|char|nchar|character|text|clob|"
            + "nclob|blob|int|integer|bigint|smallint|tinyint|number|numeric|decimal|boolean|bool|bit|timestamp|"
            + "timestamptz|date|datetime2?|time|uuid|json|jsonb|bytea|double|float|real|serial|bigserial|money)(\\(.*)?",
            FLAGS);
    private static final Pattern PRIMARY_KEY = Pattern.compile("\\bprimary\\s+key\\b", FLAGS);
    private static final Pattern FOREIGN_KEY = Pattern.compile("\\bforeign\\s+key\\s*\\(([^)]*)\\)", FLAGS);
    private static final Pattern REFERENCES = Pattern.compile("\\breferences\\b", FLAGS);
    private static final Pattern NOT_NULL = Pattern.compile("\\bnot\\s+null\\b", FLAGS);

    // Где в определении колонки заканчивается тип и начинаются ограничения
    private static final Pattern TYPE_END = Pattern.compile(
            "\\s+(?:not\\s+null|null|default|primary|references|unique|check|constraint|generated|auto_increment"
                    + "|collate|comment|on\\s+update)\\b", FLAGS);
    private static final Pattern CHAR_LENGTH = Pattern.compile(
            "^(?:n?var)?char\\w*(?:\\s+varying)?\\s*\\(\\s*(\\d{1,9})(?:\\s+\\w+)?\\s*\\)", FLAGS);

    private static final Pattern ADD_CONSTRAINT = Pattern.compile(
            "^add\\s+(?:constraint\\s+\\S+\\s+)?(?:primary\\s+key|foreign\\s+key|unique|check|index|key|exclude)\\b.*", FLAGS);
    private static final Pattern ADD_COLUMN = Pattern.compile(
            "^add\\s+(?:column\\s+)?(?:if\\s+not\\s+exists\\s+)?(\\S+)\\s+(.+)$", FLAGS);
    private static final Pattern ADD_GROUP = Pattern.compile("^add\\s*(?:column\\s*)?\\((.+)\\)$", FLAGS);
    private static final Pattern DROP_COLUMN = Pattern.compile(
            "^drop\\s+(?:column\\s+)?(?:if\\s+exists\\s+)?(\\S+).*$", FLAGS);
    private static final Pattern RENAME_TO = Pattern.compile("^rename\\s+to\\s+(\\S+)$", FLAGS);
    private static final Pattern RENAME_COLUMN = Pattern.compile(
            "^rename\\s+(?:column\\s+)?(\\S+)\\s+to\\s+(\\S+)$", FLAGS);
    private static final Pattern ALTER_TYPE = Pattern.compile(
            "^alter\\s+(?:column\\s+)?(\\S+)\\s+(?:set\\s+data\\s+)?type\\s+(.+)$", FLAGS);
    private static final Pattern SET_NOT_NULL = Pattern.compile(
            "^alter\\s+(?:column\\s+)?(\\S+)\\s+set\\s+not\\s+null$", FLAGS);
    private static final Pattern DROP_NOT_NULL = Pattern.compile(
            "^alter\\s+(?:column\\s+)?(\\S+)\\s+drop\\s+not\\s+null$", FLAGS);
    private static final Pattern MODIFY = Pattern.compile("^modify\\s+(?:column\\s+)?(\\S+)\\s+(.+)$", FLAGS);
    private static final Pattern NULLABILITY = Pattern.compile("^(not\\s+)?null$", FLAGS);
    private static final Pattern CHANGE = Pattern.compile("^change\\s+(?:column\\s+)?(\\S+)\\s+(\\S+)\\s+(.+)$", FLAGS);

    // После drop / rename стоит не имя колонки, а вид объекта: ограничение, индекс, ключ
    private static final Set<String> NOT_COLUMNS = Set.of(
            "constraint", "index", "primary", "foreign", "key", "check", "default", "not", "identity", "partition");
    private static final Pattern NUMBER = Pattern.compile("\\d+");

    public enum Kind {
        CREATE_TABLE, DROP_TABLE, RENAME_TABLE, ADD_COLUMN, DROP_COLUMN, RENAME_COLUMN, CHANGE_TYPE,
        SET_NOT_NULL, DROP_NOT_NULL, ADD_PRIMARY_KEY, ADD_FOREIGN_KEY, ADD_UNIQUE, ADD_INDEX, DROP_KEY
    }

    /**
     * @param length длина строкового типа (varchar(50) -> 50) либо null, если она не задана или тип не строковый
     */
    public record Column(String name, String type, Integer length, boolean notNull, boolean references, Path file, int line) {
    }

    /**
     * Одно изменение схемы, прочитанное из команды SQL
     *
     * @param column  колонка, к которой относится изменение; для CREATE_TABLE - null, для ADD_UNIQUE и ADD_INDEX -
     *                колонки ключа через запятую, в том порядке, в каком они в нем стоят
     * @param table   таблица; у DROP_KEY может быть пустой: индекс удаляют по имени, не называя таблицу
     * @param value   новое имя либо новый тип
     * @param columns колонки создаваемой таблицы
     * @param opaque  состав таблицы по команде не виден: create table ... as select
     */
    public record Change(
            Kind kind, String table, String column, String value, List<Column> columns, boolean primaryKey,
            boolean opaque, boolean expressionIndex, IndexFilter filter) {
        public Change(Kind kind, String table, String column, String value, List<Column> columns, boolean primaryKey,
                      boolean opaque, boolean expressionIndex) {
            this(kind, table, column, value, columns, primaryKey, opaque, expressionIndex,
                    expressionIndex ? IndexFilter.EXPRESSION : IndexFilter.ALL);
        }

        public Change(Kind kind, String table, String column, String value, List<Column> columns, boolean primaryKey,
                      boolean opaque) {
            this(kind, table, column, value, columns, primaryKey, opaque, false);
        }

        public static Change index(String table, String indexName, String columns, boolean unique, String statement) {
            Kind kind = unique ? Kind.ADD_UNIQUE : Kind.ADD_INDEX;
            boolean expression = columns.contains("(");
            return new Change(kind, table, keyColumns(columns), indexName, List.of(), false, false, expression,
                    IndexFilter.parse(statement));
        }

        private static Change of(Kind kind, String table, String column, String value) {
            return new Change(kind, table, column, value, List.of(), false, false);
        }
    }

    /**
     * Ограничение или индекс таблицы
     *
     * @param name    имя: по нему их удаляют; пустое, если имя не задано
     * @param columns колонки в том порядке, в каком они стоят в ключе, в виде, пригодном для сравнения
     * @param unique  значения в этих колонках не повторяются: уникальное ограничение, уникальный индекс, первичный ключ
     */
    /** Снимки транзакций разделяют неизменяемые индексы до переименования колонки. */
    public record Key(String name, List<String> columns, boolean unique, boolean primary, boolean expression,
                      IndexFilter filter) {
        public Key {
            columns = List.copyOf(columns);
        }

        public Key rename(String before, String after) {
            String previous = loose(before);
            IndexFilter updated = filter.renamed(before, after);
            if (!columns.contains(previous)) {
                return updated == filter ? this : new Key(name, columns, unique, primary, expression, updated);
            }
            String replacement = loose(after);
            List<String> renamed = columns.stream().map(column -> column.equals(previous) ? replacement : column).toList();
            return new Key(name, renamed, unique, primary, expression, updated);
        }
    }

    public static final class Table {
        private final String name;
        private final Path file;
        private final int line;
        private final Map<String, Column> columns = new LinkedHashMap<>();
        private final Set<String> foreignKeys = new LinkedHashSet<>();
        // Уникальные ограничения, первичный ключ и индексы
        private final List<Key> keys = new ArrayList<>();
        private boolean primaryKey;
        private boolean opaque;
        // Состав колонок в других CREATE TABLE с тем же именем: вторая база хранилища либо другая версия схемы
        private final List<Set<String>> otherDefinitions = new ArrayList<>();

        private Table(String name, Path file, int line) {
            this.name = name;
            this.file = file;
            this.line = line;
        }

        private Table copy() {
            Table copy = new Table(name, file, line);
            copy.columns.putAll(columns);
            copy.foreignKeys.addAll(foreignKeys);
            copy.otherDefinitions.addAll(otherDefinitions);
            copy.primaryKey = primaryKey;
            copy.opaque = opaque;
            copy.keys.addAll(keys);
            return copy;
        }

        public String name() {
            return name;
        }

        public Path file() {
            return file;
        }

        public int line() {
            return line;
        }

        public Collection<Column> columns() {
            return Collections.unmodifiableCollection(columns.values());
        }

        /** В PostgreSQL для GROUP BY функциональную зависимость доказывает только полный PRIMARY KEY. */
        public boolean groupedByPrimaryKey(Collection<String> group) {
            if (!primaryKey || isOpaque() || group.isEmpty()) {
                return false;
            }
            Set<String> names = new LinkedHashSet<>();
            for (String column : group) {
                String candidate = loose(column);
                if (columns.values().stream().filter(c -> loose(c.name()).equals(candidate)).count() != 1) {
                    return false;
                }
                names.add(candidate);
            }
            return keys.stream().filter(Key::primary)
                    .anyMatch(key -> !key.columns().isEmpty() && names.containsAll(key.columns()));
        }

        /** Ключи из простых колонок без выражений и частичных индексов, с точными именами из DDL. */
        public List<List<String>> declaredUniqueKeys() {
            if (isOpaque() || keys.isEmpty()) {
                return List.of();
            }
            Map<String, String> declared = new HashMap<>();
            for (Column column : columns.values()) {
                declared.merge(loose(column.name()), column.name(), (first, second) -> "");
            }
            List<List<String>> result = new ArrayList<>();
            for (Key key : keys) {
                if (!key.unique() || key.expression() || key.columns().isEmpty()) {
                    continue;
                }
                List<String> names = key.columns().stream().map(name -> declared.getOrDefault(name, "")).toList();
                if (names.stream().noneMatch(String::isEmpty)) {
                    result.add(names);
                }
            }
            return List.copyOf(result);
        }

        /** Для ON CONFLICT (a,b) нужен уникальный ключ ровно по a и b, без выражений и WHERE. */
        public boolean hasConflictKey(Collection<String> columnNames) {
            if (isOpaque() || columnNames.isEmpty()) {
                return false;
            }
            Set<String> normalized = new LinkedHashSet<>();
            for (String columnName : columnNames) {
                normalized.add(loose(columnName));
            }
            return keys.stream().anyMatch(key -> key.unique() && !key.expression()
                    && key.columns().size() == normalized.size() && normalized.containsAll(key.columns()));
        }

        public boolean isForeignKey(String name) {
            return findDeclaredColumn(name)
                    .map(column -> column.references() || foreignKeys.contains(column.name())).orElse(false);
        }

        private void removeKeys(java.util.function.Predicate<Key> matched) {
            boolean hadPrimary = keys.stream().anyMatch(Key::primary);
            keys.removeIf(matched);
            if (hadPrimary) {
                primaryKey = keys.stream().anyMatch(Key::primary);
            }
        }

        public boolean hasPrimaryKey() {
            return primaryKey;
        }

        /**
         * @return true, если состав таблицы по миграциям установить не удалось: сверять с ней код нельзя
         */
        public boolean isOpaque() {
            return opaque || isAmbiguous();
        }

        /**
         * В хранилище две базы с одноименной таблицей (ServerConfig и у базы настроек, и у базы портала) либо
         * несколько полных снимков схемы разных версий: таблица создается не один раз и с разным составом колонок.
         * К какому из определений относится код, по миграциям не видно
         *
         * @return true, если у таблицы есть другое определение с иным набором колонок
         */
        public boolean isAmbiguous() {
            if (otherDefinitions.isEmpty()) {
                return false;
            }
            Set<String> current = looseNames(columns.values());
            return otherDefinitions.stream().anyMatch(other -> !other.equals(current));
        }

        /**
         * @return true, если строку однозначно определяет уникальный индекс или ограничение на обязательных
         * колонках: это тот же ключ, только объявленный иначе
         */
        public boolean hasUniqueKey() {
            return keys.stream()
                    .filter(Key::unique)
                    .anyMatch(key -> !key.columns().isEmpty() && key.columns().stream().allMatch(this::isNotNull));
        }

        /** Для ключа в Java недостаточно UNIQUE, если несколько строк могут иметь значение NULL. */
        public boolean guaranteesDistinct(Collection<String> columnNames) {
            if (isOpaque()) {
                return false;
            }
            Set<String> required = new LinkedHashSet<>();
            for (String columnName : columnNames) {
                String candidate = loose(columnName);
                if (columns.values().stream().filter(column -> loose(column.name()).equals(candidate)).count() != 1) {
                    return false;
                }
                required.add(candidate);
            }
            return keys.stream().filter(Key::unique)
                    .anyMatch(key -> !key.columns().isEmpty() && required.containsAll(key.columns())
                            && key.columns().stream().allMatch(this::isNotNull));
        }

        private boolean isNotNull(String looseName) {
            return columns.values().stream()
                    .anyMatch(column -> column.notNull() && loose(column.name()).equals(looseName));
        }

        /**
         * @return true для таблицы-связки: каждая ее колонка - внешний ключ
         */
        public boolean isLinkTable() {
            return columns.size() > 1 && columns.values().stream()
                    .allMatch(column -> column.references() || foreignKeys.contains(column.name()));
        }

        /**
         * @return true, если строки с одинаковыми значениями в этих колонках база не примет: на них (или на часть
         * из них) есть уникальное ограничение, уникальный индекс либо первичный ключ
         */
        public boolean isUnique(Collection<String> columnNames) {
            Set<String> wanted = new LinkedHashSet<>();
            columnNames.forEach(column -> wanted.add(loose(column)));
            return keys.stream().filter(Key::unique).anyMatch(key -> wanted.containsAll(key.columns()));
        }

        /**
         * @return true, если поиску по этим колонкам поможет индекс: он начинается с одной из них. Индекс, в котором
         * колонка стоит второй или дальше, для поиска только по ней бесполезен
         */
        public boolean hasIndexOn(Collection<String> columnNames) {
            Set<IndexFilter.Fact> facts = new HashSet<>();
            for (String column : columnNames) {
                facts.add(new IndexFilter.Fact(column, IndexFilter.NON_NULL));
            }
            return hasIndexOn(columnNames, facts);
        }

        public boolean hasIndexOn(Collection<String> columnNames, Set<IndexFilter.Fact> facts) {
            for (String column : columnNames) {
                String wanted = loose(column);
                for (Key key : keys) {
                    if (wanted.equals(key.columns().getFirst()) && key.filter().covers(facts)) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * Имя сверяется без учета регистра и подчеркиваний: created_at, createdAt и CREATEDAT - одна колонка.
         * Так сверка не зависит от стратегии именования Hibernate.
         */
        public Optional<Column> find(String columnName) {
            // @Column(name = "`AppId`"): кавычки в имени - указание Hibernate экранировать его в запросе,
            // сама колонка называется AppId
            String wanted = loose(NAME_QUOTES.matcher(columnName).replaceAll(""));
            return columns.values().stream().filter(column -> loose(column.name()).equals(wanted)).findFirst();
        }

        /** В SQL нет преобразования по стратегии именования Hibernate. userId и user_id различаются. */
        public Optional<Column> findDeclaredColumn(String columnName) {
            return Optional.ofNullable(columns.get(DbSchema.name(columnName)));
        }
    }

    private final Map<String, Table> tables = new LinkedHashMap<>();
    // Изменения таблицы, которой еще нет: применяются, когда ее создадут
    private final Map<String, List<Pending>> pending = new HashMap<>();

    private record Pending(Change change, Path file, int line) {
    }

    // Удаленные таблицы: если таблицу с тем же именем создадут снова, прежний состав колонок станет вторым
    // ее определением
    private final Map<String, Table> dropped = new HashMap<>();
    private final Map<String, RemovedTable> removedTables = new HashMap<>();
    private static final Pattern VIEW = Pattern.compile(
            "(?i)^create\\s+(?:or\\s+replace\\s+)?(?:materialized\\s+)?(?:view|synonym)\\s+(?:if\\s+not\\s+exists\\s+)?([^\\s(]+)");

    public record RemovedTable(Path file, int line, String replacement) {
    }

    public Optional<RemovedTable> removedTable(String tableName) {
        return Optional.ofNullable(removedTables.get(name(tableName)));
    }

    // Заполнены только у схемы всего проекта: по ним строятся схемы отдельных приложений
    private MigrationPlan plan = new MigrationPlan(List.of());
    private Modules modules;
    private PostgresMigrations dialect = PostgresMigrations.UNKNOWN;
    private final Map<Path, DbSchema> byApplication = new HashMap<>();

    private DbSchema() {
    }

    public static DbSchema of(ScanContext context) {
        MigrationPlan selected = MigrationPlan.of(context);
        return context.indexes().module(DbSchema.class, () -> build(context, selected));
    }

    public static DbSchema build(ScanContext context) {
        return build(context, MigrationPlan.of(context));
    }

    public static DbSchema build(ScanContext context, MigrationPlan selected) {
        PostgresMigrations database = selected.scripts().isEmpty()
                ? PostgresMigrations.UNKNOWN : PostgresMigrations.application(context);
        DbSchema schema = fromScripts(selected.scripts(), database);
        schema.plan = selected;
        schema.dialect = database;
        if (!selected.scripts().isEmpty()) {
            schema.modules = Modules.of(context.sources());
        }
        return schema;
    }

    public static DbSchema of(List<TextFile> migrations) {
        return replay(migrations, (file, statement, schema, changes) -> {});
    }

    /** Схема действительна на момент вызова. Ссылку на неё нельзя хранить между операторами. */
    @FunctionalInterface
    public interface StatementVisitor {
        public void before(TextFile file, SqlStatements.Statement statement, DbSchema schema, List<Change> changes);
    }

    public static DbSchema replay(List<TextFile> migrations, StatementVisitor visitor) {
        return replayScripts(migrations.stream().map(MigrationPlan.Script::new).toList(), visitor);
    }

    public static DbSchema fromScripts(List<MigrationPlan.Script> scripts) {
        return fromScripts(scripts, PostgresMigrations.UNKNOWN);
    }

    private static DbSchema fromScripts(List<MigrationPlan.Script> scripts, PostgresMigrations dialect) {
        return replayCommands(scripts, dialect, (file, cursor, statement, schema, changes) -> {});
    }

    public void replayChanges(CommandVisitor visitor) {
        replayCommands(scripts(), dialect, visitor);
    }

    public static DbSchema replayScripts(List<MigrationPlan.Script> scripts, StatementVisitor visitor) {
        return replayCommands(scripts, PostgresMigrations.UNKNOWN, (file, cursor, statement, schema, changes) ->
                visitor.before(file, statement, schema, changes));
    }

    /** Позиция внутри changeSet известна из того же разбора, что и сама команда. */
    @FunctionalInterface
    public interface CommandVisitor {
        public void before(TextFile file, MigrationCursor cursor, SqlStatements.Statement statement,
                           DbSchema schema, List<Change> changes);
    }

    private DbSchema copy() {
        DbSchema copy = new DbSchema();
        tables.forEach((name, table) -> copy.tables.put(name, table.copy()));
        dropped.forEach((name, table) -> copy.dropped.put(name, table.copy()));
        pending.forEach((name, changes) -> copy.pending.put(name, new ArrayList<>(changes)));
        copy.removedTables.putAll(removedTables);
        return copy;
    }

    private static DbSchema replayCommands(List<MigrationPlan.Script> scripts, PostgresMigrations dialect,
                                           CommandVisitor visitor) {
        DbSchema schema = new DbSchema();
        for (MigrationPlan.Script script : scripts) {
            TextFile file = script.file();
            MigrationCursor cursor = new MigrationCursor(script);
            boolean rollback = cursor.statements().stream()
                    .anyMatch(statement -> PostgresTransaction.rollsBack(statement.text()));
            PostgresTransaction<DbSchema> transaction = null;
            boolean first = true;
            for (SqlStatements.Statement statement : cursor.statements()) {
                boolean next = cursor.advanceTo(statement.line());
                if (rollback && (next || first)) {
                    PostgresMigrations target = dialect.forFile(file).forChangeSet(file, cursor);
                    transaction = target == PostgresMigrations.POSTGRES ? new PostgresTransaction<>(DbSchema::copy) : null;
                }
                first = false;
                if (transaction != null) {
                    schema = transaction.before(schema, statement.text());
                }
                Matcher view = VIEW.matcher(statement.text());
                String restored = view.find() ? name(view.group(1)) : "";
                if (!restored.isEmpty()) {
                    schema.removedTables.remove(restored);
                }
                List<Change> changes = changes(statement.text());
                visitor.before(file, cursor, statement, schema, changes);
                for (Change change : changes) {
                    schema.apply(change, file.path(), statement.line());
                }
                if (transaction != null && (!restored.isEmpty() || !changes.isEmpty())) {
                    transaction.remember(snapshot -> {
                        if (!restored.isEmpty()) {
                            snapshot.removedTables.remove(restored);
                        }
                        changes.forEach(change -> snapshot.apply(change, file.path(), statement.line()));
                    });
                }
            }
        }
        // Восстановление завершено. Для запросов правил нужна только итоговая схема.
        schema.pending.clear();
        schema.dropped.clear();
        return schema;
    }

    /**
     * Схема, с которой работает этот код. В хранилище с несколькими приложениями у каждого свои миграции:
     * таблица users соседнего сервиса к сущности User этого сервиса отношения не имеет, и его миграции
     * сюда не входят. Миграции из модуля-библиотеки видны всем
     *
     * @param code сущность, запрос или другой узел кода, для которого нужна схема
     */
    public synchronized DbSchema visibleFrom(Node code) {
        if (modules == null || !modules.hasSeveralApplications()) {
            return this;
        }
        return Modules.fileOf(code).map(this::visibleFrom).orElse(this);
    }

    public synchronized DbSchema visibleFrom(Path file) {
        if (modules == null || !modules.hasSeveralApplications()) {
            return this;
        }
        Optional<Path> module = modules.moduleOf(file);
        if (module.isEmpty()) {
            return this;
        }
        return byApplication.computeIfAbsent(module.get(), key -> fromScripts(plan.scripts().stream()
                .filter(script -> !modules.areSeparate(script.file().path(), file))
                .toList(), dialect));
    }

    /**
     * @return миграции в порядке применения: V2__x.sql идет раньше V10__y.sql
     */
    public static List<TextFile> migrations(ScanContext context) {
        return MigrationPlan.of(context).files();
    }

    public static List<TextFile> sortedFiles(ScanContext context) {
        List<TextFile> found = context.textFiles().stream()
                .filter(TextFiles::isMigration)
                .filter(file -> !FlywayVersion.isUndo(file))
                .sorted(Comparator.comparing((TextFile file) -> file.path().toString(), DbSchema::compareNaturally))
                .toList();
        // src/test/resources/import.sql и schema.sql для тестов описывают базу, которую поднимают тесты: она
        // бывает урезанной и устаревшей. Когда у проекта есть настоящие миграции, схему задают только они
        List<TextFile> production = found.stream().filter(file -> !TestPaths.isTest(file.path())).toList();
        return FlywayVersion.order(production.isEmpty() ? found : production);
    }

    public List<TextFile> orderedMigrations() {
        return plan.files();
    }

    public List<MigrationPlan.Script> scripts() {
        return plan.scripts();
    }

    public boolean isEmpty() {
        return tables.isEmpty();
    }

    public Collection<Table> tables() {
        return Collections.unmodifiableCollection(tables.values());
    }

    public Optional<Table> find(String tableName) {
        String wanted = loose(name(tableName));
        return tables.values().stream().filter(table -> loose(table.name()).equals(wanted)).findFirst();
    }

    /** Поиск из нативного SQL без преобразования подчёркиваний. */
    public Optional<Table> findDeclaredTable(String tableName) {
        return Optional.ofNullable(tables.get(name(tableName)));
    }

    /**
     * @return изменения схемы, которые делает команда; пустой список, если команда схему не меняет либо не понята
     */
    public static List<Change> changes(String statement) {
        String original = statement;
        statement = ddl(statement);
        Matcher create = CREATE_TABLE.matcher(statement);
        if (create.matches()) {
            // Временная таблица живет до конца сеанса: частью схемы она не становится
            if (create.group(1) != null && !create.group(1).toLowerCase(Locale.ROOT).startsWith("unlogged")) {
                return List.of();
            }
            String created = name(create.group(2));
            List<Change> changes = new ArrayList<>();
            Definition definition = definition(created, create.group(3));
            changes.add(createTable(definition));
            keysOf(definition.parts()).forEach(key -> changes.add(new Change(
                    key.unique() ? Kind.ADD_UNIQUE : Kind.ADD_INDEX, created, key.columns(), key.name(),
                    List.of(), key.primary(), false)));
            return changes;
        }
        Matcher index = CREATE_INDEX.matcher(statement);
        if (index.matches()) {
            String columns = index.group(INDEX_COLUMNS);
            int end = closingParenthesis(columns);
            // Частичный UNIQUE гарантирует уникальность лишь внутри своего предиката.
            boolean unique = index.group(INDEX_UNIQUE) != null && end >= 0
                    && !FILTERED_INDEX.matcher(columns.substring(end + 1)).find();
            String indexName = index.group(INDEX_NAME) == null ? null : name(index.group(INDEX_NAME));
            return end < 0 ? List.of() : List.of(Change.index(name(index.group(INDEX_TABLE)), indexName,
                    columns.substring(1, end), unique, original));
        }
        Matcher dropIndex = DROP_INDEX.matcher(statement);
        if (dropIndex.matches()) {
            return List.of(Change.of(Kind.DROP_KEY,
                    dropIndex.group(2) == null ? UNKNOWN_TABLE : name(dropIndex.group(2)), null, name(dropIndex.group(1))));
        }
        Matcher drop = DROP_TABLE.matcher(statement);
        if (drop.matches()) {
            List<Change> changes = new ArrayList<>();
            for (String table : drop.group(1).split(",")) {
                changes.add(Change.of(Kind.DROP_TABLE, name(table.trim()), null, null));
            }
            return changes;
        }
        Matcher rename = RENAME_TABLE.matcher(statement);
        if (rename.matches()) {
            return List.of(Change.of(Kind.RENAME_TABLE, name(rename.group(1)), null, name(rename.group(2))));
        }
        Matcher alter = ALTER_TABLE.matcher(statement);
        if (!alter.matches()) {
            return List.of();
        }
        String table = name(alter.group(1));
        List<Change> changes = new ArrayList<>();
        for (String action : actions(alter.group(2))) {
            alterAction(table, action, changes);
        }
        return changes;
    }

    /** Строки DEFAULT и COMMENT не определяют колонки и ограничения, даже если в них есть SQL. */
    public static String ddl(String statement) {
        if (statement.regionMatches(true, 0, "create", 0, 6)
                || statement.regionMatches(true, 0, "alter", 0, 5)) {
            return SqlLexer.maskLiterals(statement);
        }
        return statement;
    }

    public record Definition(String table, List<String> parts, boolean opaque) {
    }

    public static Optional<Definition> definitionOf(String statement) {
        if (!statement.regionMatches(true, 0, "create", 0, 6)) {
            return Optional.empty();
        }
        Matcher create = CREATE_TABLE.matcher(ddl(statement));
        if (!create.matches()) {
            return Optional.empty();
        }
        return Optional.of(definition(name(create.group(2)), create.group(3)));
    }

    public static Definition definition(String table, String rest) {
        int end = rest.startsWith("(") ? closingParenthesis(rest) : -1;
        if (end < 0) {
            return new Definition(table, List.of(), true);
        }
        List<String> parts = splitTopLevel(rest.substring(1, end));
        boolean opaque = COPIED_COLUMNS.matcher(rest.substring(end + 1).stripLeading()).find()
                || parts.stream().anyMatch(part -> COPIED_COLUMNS.matcher(part.stripLeading()).find());
        return new Definition(table, parts, opaque);
    }

    public record AddedColumn(String table, String column, String definition) {
    }

    /** Каждая секция ADD имеет собственное значение DEFAULT. */
    public static List<AddedColumn> addedColumns(String statement) {
        if (!statement.regionMatches(true, 0, "alter", 0, 5)) {
            return List.of();
        }
        Matcher alter = ALTER_TABLE.matcher(ddl(statement));
        if (!alter.matches()) {
            return List.of();
        }
        List<AddedColumn> columns = new ArrayList<>();
        for (String action : actions(alter.group(2))) {
            Matcher column = ADD_COLUMN.matcher(action);
            if (!ADD_CONSTRAINT.matcher(action).matches() && column.matches()) {
                columns.add(new AddedColumn(name(alter.group(1)), column.group(1), column.group(2)));
            }
        }
        return columns;
    }

    public static List<String> actions(String clause) {
        List<String> actions = new ArrayList<>();
        for (String part : splitTopLevel(clause)) {
            String action = part.trim();
            Matcher group = ADD_GROUP.matcher(action);
            if (group.matches()) {
                // Oracle и MySQL допускают ADD (x INT, y NUMBER(8, 2)).
                for (String definition : splitTopLevel(group.group(1))) {
                    actions.add("ADD " + definition.trim());
                }
            } else {
                actions.add(action);
            }
        }
        return actions;
    }

    /**
     * @return имя без кавычек и схемы, в нижнем регистре: "public"."Orders" -> orders
     */
    public static String name(String raw) {
        String cleaned = NAME_QUOTES.matcher(raw).replaceAll("").toLowerCase(Locale.ROOT);
        return cleaned.substring(cleaned.lastIndexOf('.') + 1);
    }

    private static String loose(String name) {
        return name.toLowerCase(Locale.ROOT).replace("_", "");
    }

    public static Change createTable(Definition declaration) {
        List<Column> columns = new ArrayList<>();
        Set<String> referencing = new LinkedHashSet<>();
        Set<String> primaryColumns = new LinkedHashSet<>();
        boolean primaryKey = false;
        for (String part : declaration.parts()) {
            String definition = part.trim();
            if (definition.isEmpty()) {
                continue;
            }
            if (isConstraint(definition)) {
                if (PRIMARY_KEY.matcher(definition).find()) {
                    primaryKey = true;
                    Matcher key = UNIQUE_KEY.matcher(definition);
                    if (key.find()) {
                        primaryColumns.addAll(List.of(keyColumns(key.group(1)).split(COLUMNS_DELIMITER)));
                    }
                }
                referencing.addAll(foreignKeyColumns(definition));
                continue;
            }
            Column column = column(definition);
            if (column != null) {
                primaryKey |= PRIMARY_KEY.matcher(definition).find();
                columns.add(column);
            }
        }
        // Табличный PRIMARY KEY делает каждый свой столбец обязательным.
        List<Column> resolved = columns.stream()
                .map(column -> primaryColumns.contains(column.name()) && !column.notNull()
                        ? new Column(column.name(), column.type(), column.length(), true,
                                column.references(), column.file(), column.line()) : column)
                .map(column -> referencing.contains(column.name()) ? withReference(column) : column)
                .toList();
        return new Change(Kind.CREATE_TABLE, declaration.table(), null, null, resolved, primaryKey, declaration.opaque());
    }

    // Строка таблицы - ограничение или индекс, а не колонка. KEY VARCHAR(255) - колонка с именем-ключевым словом,
    // а KEY idx (a) - индекс MySQL: различаются тем, стоит ли вторым словом тип
    public static boolean isConstraint(String definition) {
        if (!CONSTRAINT_START.matcher(definition).matches()) {
            return false;
        }
        String[] words = SPACES.split(definition, 3);
        return words.length < 2 || !COLUMN_TYPE.matcher(words[1]).matches();
    }

    // Ключи создаваемой таблицы: объявленные у колонки, отдельным ограничением и обычные индексы
    public static List<DeclaredKey> keysOf(List<String> parts) {
        List<DeclaredKey> keys = new ArrayList<>();
        for (String part : parts) {
            String definition = part.trim();
            if (definition.isEmpty()) {
                continue;
            }
            if (isConstraint(definition)) {
                tableKey(definition).ifPresent(keys::add);
            } else if (UNIQUE.matcher(definition).find() || PRIMARY_KEY.matcher(definition).find()) {
                keys.add(new DeclaredKey(constraintName(definition), keyColumns(SPACES.split(definition)[0]),
                        true, PRIMARY_KEY.matcher(definition).find()));
            }
        }
        return keys;
    }

    // Ключ, объявленный отдельной строкой таблицы: unique (a, b), primary key (a), index idx (a)
    private static Optional<DeclaredKey> tableKey(String definition) {
        Matcher unique = UNIQUE_KEY.matcher(definition);
        if (unique.find()) {
            return Optional.of(new DeclaredKey(constraintName(definition), keyColumns(unique.group(1)),
                    true, PRIMARY_KEY.matcher(definition).find()));
        }
        Matcher plain = PLAIN_INDEX.matcher(definition);
        if (!plain.find()) {
            return Optional.empty();
        }
        String name = plain.group(1) == null ? null : name(plain.group(1));
        return Optional.of(new DeclaredKey(name, keyColumns(plain.group(2)), false));
    }

    /**
     * @param name    имя ограничения или индекса либо null, если оно не задано
     * @param columns колонки ключа через запятую
     * @param unique  ключ уникальный
     */
    public record DeclaredKey(String name, String columns, boolean unique, boolean primary) {
        public DeclaredKey(String name, String columns, boolean unique) {
            this(name, columns, unique, false);
        }
    }

    // constraint uq_email unique (email) -> uq_email
    private static String constraintName(String definition) {
        Matcher constraint = CONSTRAINT_NAME.matcher(definition);
        return constraint.find() ? name(constraint.group(1)) : null;
    }

    // email, lower(email), email desc -> email: из выражения индекса берется сама колонка
    private static String keyColumns(String list) {
        List<String> columns = new ArrayList<>();
        for (String part : splitTopLevel(list)) {
            String item = part.trim();
            int open = item.indexOf('(');
            Matcher identifier = IDENTIFIER.matcher(open < 0 ? item : item.substring(open + 1));
            if (identifier.find()) {
                columns.add(name(identifier.group()));
            }
        }
        return String.join(COLUMNS_DELIMITER, columns);
    }

    private static void alterAction(String table, String action, List<Change> changes) {
        if (ADD_CONSTRAINT.matcher(action).matches()) {
            Matcher key = UNIQUE_KEY.matcher(action);
            Matcher plain = PLAIN_INDEX.matcher(action);
            if (key.find()) {
                changes.add(new Change(Kind.ADD_UNIQUE, table, keyColumns(key.group(1)), constraintName(action),
                        List.of(), PRIMARY_KEY.matcher(action).find(), false));
            } else if (plain.find()) {
                changes.add(Change.of(Kind.ADD_INDEX, table, keyColumns(plain.group(2)),
                        plain.group(1) == null ? null : name(plain.group(1))));
            }
            if (PRIMARY_KEY.matcher(action).find()) {
                changes.add(Change.of(Kind.ADD_PRIMARY_KEY, table, null, null));
            }
            foreignKeyColumns(action).forEach(column -> changes.add(Change.of(Kind.ADD_FOREIGN_KEY, table, column, null)));
            return;
        }
        Matcher dropConstraint = DROP_CONSTRAINT.matcher(action);
        if (dropConstraint.matches()) {
            changes.add(Change.of(Kind.DROP_KEY, table, null, name(dropConstraint.group(1))));
            return;
        }
        Matcher renameTo = RENAME_TO.matcher(action);
        if (renameTo.matches()) {
            changes.add(Change.of(Kind.RENAME_TABLE, table, null, name(renameTo.group(1))));
            return;
        }
        Matcher renameColumn = RENAME_COLUMN.matcher(action);
        if (renameColumn.matches()) {
            if (!NOT_COLUMNS.contains(renameColumn.group(1).toLowerCase(Locale.ROOT))) {
                changes.add(Change.of(Kind.RENAME_COLUMN, table, name(renameColumn.group(1)), name(renameColumn.group(2))));
            }
            return;
        }
        Matcher setNotNull = SET_NOT_NULL.matcher(action);
        if (setNotNull.matches()) {
            changes.add(Change.of(Kind.SET_NOT_NULL, table, name(setNotNull.group(1)), null));
            return;
        }
        Matcher dropNotNull = DROP_NOT_NULL.matcher(action);
        if (dropNotNull.matches()) {
            changes.add(Change.of(Kind.DROP_NOT_NULL, table, name(dropNotNull.group(1)), null));
            return;
        }
        Matcher type = ALTER_TYPE.matcher(action);
        if (type.matches()) {
            changes.add(Change.of(Kind.CHANGE_TYPE, table, name(type.group(1)), typeOf(type.group(2))));
            return;
        }
        Matcher modify = MODIFY.matcher(action);
        if (modify.matches()) {
            // modify col null / not null (Oracle, MySQL) меняет только обязательность, тип остается прежним
            Matcher nullability = NULLABILITY.matcher(modify.group(2).trim());
            if (nullability.matches()) {
                Kind kind = nullability.group(1) == null ? Kind.DROP_NOT_NULL : Kind.SET_NOT_NULL;
                changes.add(Change.of(kind, table, name(modify.group(1)), null));
            } else {
                changes.add(Change.of(Kind.CHANGE_TYPE, table, name(modify.group(1)), typeOf(modify.group(2))));
            }
            return;
        }
        Matcher change = CHANGE.matcher(action);
        if (change.matches()) {
            String from = name(change.group(1));
            String to = name(change.group(2));
            if (!from.equals(to)) {
                changes.add(Change.of(Kind.RENAME_COLUMN, table, from, to));
            }
            changes.add(Change.of(Kind.CHANGE_TYPE, table, to, typeOf(change.group(3))));
            return;
        }
        Matcher add = ADD_COLUMN.matcher(action);
        if (add.matches()) {
            Column column = column(add.group(1) + " " + add.group(2));
            if (column != null) {
                changes.add(new Change(Kind.ADD_COLUMN, table, column.name(), null, List.of(column),
                        PRIMARY_KEY.matcher(action).find(), false));
                if (UNIQUE.matcher(action).find() || PRIMARY_KEY.matcher(action).find()) {
                    changes.add(new Change(Kind.ADD_UNIQUE, table, column.name(), constraintName(action),
                            List.of(), PRIMARY_KEY.matcher(action).find(), false));
                }
            }
            return;
        }
        Matcher drop = DROP_COLUMN.matcher(action);
        if (drop.matches() && !NOT_COLUMNS.contains(drop.group(1).toLowerCase(Locale.ROOT))) {
            changes.add(Change.of(Kind.DROP_COLUMN, table, name(drop.group(1)), null));
        }
    }

    // id bigint not null primary key
    private static Column column(String definition) {
        int space = nameEnd(definition);
        if (space < 0) {
            return null;
        }
        String rest = definition.substring(space + 1).trim();
        String type = typeOf(rest);
        Matcher length = CHAR_LENGTH.matcher(type);
        return new Column(
                name(definition.substring(0, space)),
                type,
                length.find() ? Integer.valueOf(length.group(1)) : null,
                NOT_NULL.matcher(rest).find() || PRIMARY_KEY.matcher(rest).find(),
                REFERENCES.matcher(rest).find(),
                null,
                0);
    }

    // Где кончается имя колонки: у имени в кавычках - на закрывающей кавычке (`id`INT NOT NULL пишут и без
    // пробела), у обычного - на первом пробеле. Возвращается место, после которого идет тип
    public static int nameEnd(String definition) {
        if (!definition.isEmpty() && NAME_OPENINGS.indexOf(definition.charAt(0)) >= 0) {
            char closing = NAME_CLOSINGS.charAt(NAME_OPENINGS.indexOf(definition.charAt(0)));
            int end = definition.indexOf(closing, 1);
            if (end > 0 && end + 1 < definition.length()) {
                return Character.isWhitespace(definition.charAt(end + 1)) ? end + 1 : end;
            }
        }
        return definition.indexOf(' ');
    }

    private static String typeOf(String definition) {
        Matcher end = TYPE_END.matcher(" " + definition);
        String type = end.find() ? definition.substring(0, Math.max(0, end.start() - 1)) : definition;
        return type.trim().toLowerCase(Locale.ROOT);
    }

    private static List<String> foreignKeyColumns(String text) {
        List<String> columns = new ArrayList<>();
        Matcher foreignKey = FOREIGN_KEY.matcher(text);
        while (foreignKey.find()) {
            for (String column : foreignKey.group(1).split(",")) {
                columns.add(name(column.trim()));
            }
        }
        return columns;
    }

    private static Column withReference(Column column) {
        return new Column(column.name(), column.type(), column.length(), column.notNull(), true, column.file(), column.line());
    }

    private static Set<String> looseNames(Collection<Column> columns) {
        Set<String> names = new HashSet<>();
        columns.forEach(column -> names.add(loose(column.name())));
        return names;
    }

    private void apply(Change change, Path file, int line) {
        Table table = tables.get(change.table());
        switch (change.kind()) {
            case CREATE_TABLE -> {
                removedTables.remove(change.table());
                // create table if not exists для уже известной таблицы ее не меняет, но ее состав запоминается:
                // второе определение с другими колонками делает таблицу неоднозначной
                if (table != null && !change.opaque() && !change.columns().isEmpty()) {
                    table.otherDefinitions.add(looseNames(change.columns()));
                }
                if (table == null) {
                    Table created = new Table(change.table(), file, line);
                    created.opaque = change.opaque();
                    created.primaryKey = change.primaryKey();
                    change.columns().forEach(column -> created.columns.put(column.name(), placed(column, file, line)));
                    // DROP TABLE IF EXISTS x; CREATE TABLE x (...) в полном снимке схемы: прежнее определение
                    // не забывается
                    Table previous = dropped.remove(change.table());
                    if (previous != null) {
                        created.otherDefinitions.addAll(previous.otherDefinitions);
                        created.otherDefinitions.add(looseNames(previous.columns.values()));
                    }
                    tables.put(change.table(), created);
                    // Изменения, которые встретились раньше самой таблицы: файлы Liquibase подключаются через include
                    // в своем порядке, а не в порядке путей
                    for (Pending earlier : pending.getOrDefault(change.table(), List.of())) {
                        applyToTable(created, earlier.change(), earlier.file(), earlier.line());
                    }
                    pending.remove(change.table());
                }
            }
            case DROP_TABLE -> {
                Table removed = tables.remove(change.table());
                if (removed != null) {
                    dropped.put(change.table(), removed);
                    if (!removed.isOpaque()) {
                        removedTables.put(change.table(), new RemovedTable(file, line, ""));
                    }
                }
            }
            // Индекс удаляют по имени, не называя таблицу: ищем его во всех
            case DROP_KEY -> (table == null ? tables.values() : List.of(table))
                    .forEach(found -> found.removeKeys(key -> change.value().equals(key.name())));
            case RENAME_TABLE -> {
                removedTables.remove(change.value());
                if (table != null) {
                    if (!table.isOpaque()) {
                        removedTables.put(change.table(), new RemovedTable(file, line, change.value()));
                    }
                    tables.remove(change.table());
                    Table renamed = new Table(change.value(), table.file, table.line);
                    renamed.otherDefinitions.addAll(table.otherDefinitions);
                    renamed.columns.putAll(table.columns);
                    renamed.foreignKeys.addAll(table.foreignKeys);
                    renamed.keys.addAll(table.keys);
                    renamed.primaryKey = table.primaryKey;
                    renamed.opaque = table.opaque;
                    tables.put(change.value(), renamed);
                }
            }
            default -> {
                if (table != null) {
                    applyToTable(table, change, file, line);
                } else if (change.table() != null) {
                    pending.computeIfAbsent(change.table(), name -> new ArrayList<>()).add(new Pending(change, file, line));
                }
            }
        }
    }

    private void applyToTable(Table table, Change change, Path file, int line) {
        Column column = change.column() == null ? null : table.columns.get(change.column());
        switch (change.kind()) {
            case ADD_COLUMN -> {
                change.columns().forEach(added -> table.columns.putIfAbsent(added.name(), placed(added, file, line)));
                table.primaryKey |= change.primaryKey();
            }
            case DROP_COLUMN -> {
                table.columns.remove(change.column());
                // Вместе с колонкой исчезают ограничение и индекс, в которые она входила
                table.removeKeys(key -> key.columns().contains(loose(change.column()))
                        || key.filter().required().stream().anyMatch(fact -> fact.column().equals(change.column())));
            }
            case ADD_UNIQUE, ADD_INDEX -> {
                // Набор с порядком вставки: колонка в ключе одна, а ее место в нем важно
                Set<String> key = new LinkedHashSet<>();
                for (String name : change.column().split(COLUMNS_DELIMITER)) {
                    if (!name.isBlank()) {
                        key.add(loose(name));
                    }
                }
                if (!key.isEmpty()) {
                    table.keys.add(new Key(change.value() == null ? "" : change.value(), List.copyOf(key),
                            change.kind() == Kind.ADD_UNIQUE, change.primaryKey(), change.expressionIndex(), change.filter()));
                    if (change.primaryKey()) {
                        for (String name : change.column().split(COLUMNS_DELIMITER)) {
                            table.columns.computeIfPresent(name, (keyName, old) -> old.notNull() ? old
                                    : new Column(keyName, old.type(), old.length(), true,
                                    old.references(), old.file(), old.line()));
                        }
                    }
                }
            }
            case ADD_PRIMARY_KEY -> table.primaryKey = true;
            case ADD_FOREIGN_KEY -> table.foreignKeys.add(change.column());
            case RENAME_COLUMN -> {
                if (column != null) {
                    table.columns.remove(change.column());
                    table.columns.put(change.value(), new Column(change.value(), column.type(), column.length(),
                            column.notNull(), column.references(), column.file(), column.line()));
                    // Место колонки в ключе при переименовании сохраняется: от него зависит, поможет ли индекс
                    table.keys.replaceAll(key -> key.rename(change.column(), change.value()));
                }
            }
            case CHANGE_TYPE -> {
                if (column != null) {
                    Matcher length = CHAR_LENGTH.matcher(change.value());
                    table.columns.put(column.name(), new Column(column.name(), change.value(),
                            length.find() ? Integer.valueOf(length.group(1)) : null,
                            column.notNull(), column.references(), column.file(), column.line()));
                }
            }
            case SET_NOT_NULL, DROP_NOT_NULL -> {
                if (column != null) {
                    table.columns.put(column.name(), new Column(column.name(), column.type(), column.length(),
                            change.kind() == Kind.SET_NOT_NULL, column.references(), column.file(), column.line()));
                }
            }
            default -> {
                // остальные изменения относятся к таблице целиком и обработаны выше
            }
        }
    }

    private Column placed(Column column, Path file, int line) {
        return new Column(column.name(), column.type(), column.length(), column.notNull(), column.references(), file, line);
    }

    // Запятые внутри скобок (numeric(10, 2), primary key (a, b)) части не разделяют
    public static List<String> splitTopLevel(String body) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int index = 0; index < body.length(); index++) {
            char symbol = body.charAt(index);
            if (NAME_OPENINGS.indexOf(symbol) >= 0) {
                index = endOfName(body, index);
            } else if (symbol == '(') {
                depth++;
            } else if (symbol == ')') {
                depth--;
            } else if (symbol == ',' && depth == 0) {
                parts.add(body.substring(start, index));
                start = index + 1;
            }
        }
        parts.add(body.substring(start));
        return parts;
    }

    // Позиция скобки, закрывающей ту, с которой начинается текст
    public static int closingParenthesis(String text) {
        int depth = 0;
        for (int index = 0; index < text.length(); index++) {
            char symbol = text.charAt(index);
            if (NAME_OPENINGS.indexOf(symbol) >= 0) {
                index = endOfName(text, index);
            } else if (symbol == '(') {
                depth++;
            } else if (symbol == ')' && --depth == 0) {
                return index;
            }
        }
        return -1;
    }

    public static int endOfName(String text, int start) {
        char closing = NAME_CLOSINGS.charAt(NAME_OPENINGS.indexOf(text.charAt(start)));
        int end = SqlLexer.quotedEnd(text, start, closing);
        return end < 0 ? text.length() - 1 : end - 1;
    }

    // Числа внутри имен сравниваются как числа: иначе V10 оказалась бы раньше V2
    private static int compareNaturally(String left, String right) {
        Matcher leftNumbers = NUMBER.matcher(left);
        Matcher rightNumbers = NUMBER.matcher(right);
        int leftPosition = 0;
        int rightPosition = 0;
        while (leftNumbers.find() && rightNumbers.find()) {
            int text = left.substring(leftPosition, leftNumbers.start())
                    .compareTo(right.substring(rightPosition, rightNumbers.start()));
            if (text != 0) {
                return text;
            }
            String leftNumber = LEADING_ZEROS.matcher(leftNumbers.group()).replaceFirst("");
            String rightNumber = LEADING_ZEROS.matcher(rightNumbers.group()).replaceFirst("");
            int number = leftNumber.length() != rightNumber.length()
                    ? Integer.compare(leftNumber.length(), rightNumber.length())
                    : leftNumber.compareTo(rightNumber);
            if (number != 0) {
                return number;
            }
            leftPosition = leftNumbers.end();
            rightPosition = rightNumbers.end();
        }
        return left.substring(leftPosition).compareTo(right.substring(rightPosition));
    }
}
