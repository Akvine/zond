package ru.akvine.zond.rules.files;

import lombok.experimental.UtilityClass;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.XmlElement;
import ru.akvine.zond.parsers.XmlParser;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlParser;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Журнал изменений Liquibase в XML или YAML. Каждое изменение переводится в равнозначную команду SQL,
 * поэтому правила для миграций проверяют журнал так же, как обычный SQL-файл.
 */
@UtilityClass
public class Liquibase {
    private static final String ROOT = "databaseChangeLog";
    private static final String CHANGE_SET = "changeSet";
    private static final String CHANGES = "changes";
    private static final String ID = "id";
    // --changeset автор:id в SQL-файле формата Liquibase
    private static final Pattern SQL_CHANGE_SET = Pattern.compile("^\\s*--\\s*changeset\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern FORMATTED_SQL = Pattern.compile(
            "(?i)^\\s*\\uFEFF?\\s*--\\s*liquibase\\s+formatted\\s+sql\\b.*");
    private static final Pattern CHANGE_SET_ID = Pattern.compile(
            "(?i)^\\s*--\\s*changeset\\s+([^\\s:]+):([^\\s]+)");
    private static final Pattern SQL_CONDITION = Pattern.compile(
            "(?i)\\s+(context|contextFilter|dbms|labels|logicalFilePath):\\s*(\"[^\"]*\"|\\S+)");
    private static final String AUTHOR = "author";
    // Атрибуты, от которых зависит, выполнится ли набор при этом запуске
    private static final List<String> CONDITIONS = List.of("context", "contextFilter", "dbms", "labels");
    private static final String COLUMN = "column";
    private static final String COLUMNS = "columns";
    private static final String CONSTRAINTS = "constraints";
    private static final String WHERE = "where";
    private static final String SQL = "sql";

    // Части набора изменений, которые сами изменениями не являются. Откат (rollback) выполняется,
    // только когда миграцию отменяют, - проверять его как миграцию нельзя
    private static final Set<String> NOT_CHANGES =
            Set.of("rollback", "preConditions", "comment", "validCheckSum", "modifySql", "property");

    private static final String TABLE_NAME = "tableName";
    private static final String COLUMN_NAME = "columnName";
    private static final String COLUMN_NAMES = "columnNames";
    private static final String NAME = "name";
    private static final String TYPE = "type";
    private static final String DEFAULT_VALUE_PREFIX = "defaultValue";
    private static final String VALUE_PREFIX = "value";
    private static final String AUTO_INCREMENT = "autoIncrement";
    private static final String NULLABLE = "nullable";
    private static final String PRIMARY_KEY = "primaryKey";
    private static final String UNIQUE = "unique";
    private static final String REFERENCES = "references";
    private static final String REFERENCED_TABLE = "referencedTableName";
    private static final String TRUE = "true";
    private static final String FALSE = "false";
    private static final String UNKNOWN_TYPE = "unknown";
    private static final String UNNAMED = "unnamed";

    /**
     * Колонка изменения: ее атрибуты вместе с атрибутами вложенного constraints
     */
    private record Column(Map<String, String> attributes, int line) {

        public String get(String key) {
            return attributes.getOrDefault(key, "");
        }

        // defaultValue, defaultValueNumeric, defaultValueComputed и прочие; value* заполняет уже существующие строки
        public boolean hasValue() {
            return TRUE.equalsIgnoreCase(get(AUTO_INCREMENT)) || attributes.keySet().stream()
                    .anyMatch(key -> key.startsWith(DEFAULT_VALUE_PREFIX) || key.startsWith(VALUE_PREFIX));
        }

        public boolean references() {
            return !get(REFERENCES).isEmpty() || !get(REFERENCED_TABLE).isEmpty();
        }

        // references="customers(id)" либо referencedTableName="customers"
        public String referenced() {
            return get(REFERENCES).isEmpty() ? get(REFERENCED_TABLE) : get(REFERENCES);
        }
    }

    /**
     * Одно изменение набора: createTable, addColumn, dropTable и так далее
     *
     * @param multiline текст SQL занимает несколько строк и начинается со строки после line
     */
    private record Change(
            String name, Map<String, String> attributes, List<Column> columns, String where, String sql,
            int line, boolean multiline) {

        public String get(String key) {
            return attributes.getOrDefault(key, "");
        }
    }

    /**
     * Набор изменений журнала: Liquibase различает наборы по id, автору и файлу.
     * Условие - то, при каком запуске набор выполняется (context, dbms, labels); пусто - при любом
     */
    public record ChangeSet(String id, String author, String condition, int line, LiquibaseFilters.Selection filter) {
        public ChangeSet(String id, String author, String condition, int line) {
            this(id, author, condition, line, LiquibaseFilters.Selection.NONE);
        }
    }

    public List<ChangeSet> changeSets(TextFile file) {
        List<ChangeSet> changeSets = new ArrayList<>();
        if (file.type() == TextFileType.SQL) {
            if (isFormattedSql(file)) {
                SqlStatements.parse(file.lines(), line -> {
                    String directive = file.lines().get(line - 1);
                    Matcher identifier = CHANGE_SET_ID.matcher(directive);
                    if (identifier.find()) {
                        changeSets.add(new ChangeSet(identifier.group(2), identifier.group(1),
                                sqlCondition(directive), line, sqlFilter(directive)));
                    }
                });
            }
            return changeSets;
        }
        if (file.type() == TextFileType.LIQUIBASE_XML) {
            XmlParser.parse(file.lines()).ifPresent(root -> root.descendants(CHANGE_SET).forEach(changeSet ->
                    changeSets.add(new ChangeSet(changeSet.attribute(ID), changeSet.attribute(AUTHOR),
                            condition(changeSet::attribute), changeSet.line(), filter(changeSet::attribute)))));
            return changeSets;
        }
        for (YamlNode document : YamlParser.parse(file.lines()).orElse(List.of())) {
            for (YamlNode item : document.get(ROOT).items()) {
                YamlNode changeSet = item.get(CHANGE_SET);
                if (changeSet.exists()) {
                    changeSets.add(new ChangeSet(changeSet.get(ID).text(), changeSet.get(AUTHOR).text(),
                            condition(name -> changeSet.get(name).text()), changeSet.line(),
                            filter(name -> changeSet.get(name).text())));
                }
            }
        }
        return changeSets;
    }

    public boolean isFormattedSql(TextFile file) {
        return file.type() == TextFileType.SQL && file.lines().stream()
                .filter(line -> !line.isBlank()).findFirst().filter(line -> FORMATTED_SQL.matcher(line).matches())
                .isPresent();
    }

    public LiquibaseFilters.Selection sqlFilter(String directive) {
        Map<String, String> values = new LinkedHashMap<>();
        Matcher matcher = SQL_CONDITION.matcher(directive);
        while (matcher.find()) {
            String value = matcher.group(2).toLowerCase(Locale.ROOT);
            if (value.startsWith("\"") && value.endsWith("\"") && value.length() >= 2) {
                value = value.substring(1, value.length() - 1);
            }
            values.put(matcher.group(1).toLowerCase(Locale.ROOT), value);
        }
        return filter(name -> values.getOrDefault(name.toLowerCase(Locale.ROOT), ""));
    }

    public LiquibaseFilters.Selection filter(Function<String, String> attribute) {
        String context = attribute.apply("contextFilter");
        if (context.isBlank()) {
            context = attribute.apply("context");
        }
        return new LiquibaseFilters.Selection(context.strip().toLowerCase(Locale.ROOT),
                attribute.apply("labels").strip().toLowerCase(Locale.ROOT),
                attribute.apply("dbms").strip().toLowerCase(Locale.ROOT));
    }

    public String sqlCondition(String directive) {
        Map<String, String> conditions = new LinkedHashMap<>();
        Matcher matcher = SQL_CONDITION.matcher(directive);
        while (matcher.find()) {
            conditions.put(matcher.group(1).toLowerCase(Locale.ROOT), matcher.group(2).toLowerCase(Locale.ROOT));
        }
        return conditions.isEmpty() ? "" : conditions.toString();
    }

    // context="mysql", dbms="postgresql": условия запуска набора одной строкой
    private String condition(Function<String, String> attribute) {
        return CONDITIONS.stream()
                .map(name -> attribute.apply(name).trim().toLowerCase(Locale.ROOT))
                .filter(value -> !value.isEmpty())
                .collect(Collectors.joining("|"));
    }

    /**
     * @return строки, с которых в файле начинаются наборы изменений: в журнале XML и YAML либо в SQL-файле
     * с пометками "--changeset". Пустой список - файл целиком является одной миграцией
     */
    public List<Integer> changeSetLines(TextFile file) {
        if (file.type() != TextFileType.SQL) {
            return changeSets(file).stream().map(ChangeSet::line).toList();
        }
        List<Integer> lines = new ArrayList<>();
        for (int index = 0; index < file.lines().size(); index++) {
            if (SQL_CHANGE_SET.matcher(file.lines().get(index)).find()) {
                lines.add(index + 1);
            }
        }
        return lines;
    }

    public List<SqlStatements.Statement> statements(TextFile file) {
        List<Change> changes = file.type() == TextFileType.LIQUIBASE_XML ? xmlChanges(file) : yamlChanges(file);
        List<SqlStatements.Statement> statements = new ArrayList<>();
        for (Change change : changes) {
            translate(change, statements);
        }
        return statements;
    }

    private List<Change> xmlChanges(TextFile file) {
        List<Change> changes = new ArrayList<>();
        XmlParser.parse(file.lines()).ifPresent(root -> {
            for (XmlElement changeSet : root.descendants(CHANGE_SET)) {
                for (XmlElement element : changeSet.children()) {
                    if (!NOT_CHANGES.contains(element.name())) {
                        changes.add(xmlChange(element));
                    }
                }
            }
        });
        return changes;
    }

    private Change xmlChange(XmlElement element) {
        List<Column> columns = new ArrayList<>();
        for (XmlElement column : element.children(COLUMN)) {
            Map<String, String> attributes = new LinkedHashMap<>(column.attributes());
            column.child(CONSTRAINTS).ifPresent(constraints -> attributes.putAll(constraints.attributes()));
            columns.add(new Column(attributes, column.line()));
        }
        return new Change(
                element.name(), element.attributes(), columns, element.childText(WHERE), element.text(),
                element.line(), false);
    }

    private List<Change> yamlChanges(TextFile file) {
        List<Change> changes = new ArrayList<>();
        for (YamlNode document : YamlParser.parse(file.lines()).orElse(List.of())) {
            for (YamlNode item : document.get(ROOT).items()) {
                for (YamlNode change : item.get(CHANGE_SET).get(CHANGES).items()) {
                    change.entries().forEach((name, body) -> changes.add(yamlChange(name, body)));
                }
            }
        }
        return changes;
    }

    private Change yamlChange(String name, YamlNode body) {
        List<Column> columns = new ArrayList<>();
        for (YamlNode item : body.get(COLUMNS).items()) {
            YamlNode column = item.get(COLUMN);
            Map<String, String> attributes = scalars(column);
            attributes.putAll(scalars(column.get(CONSTRAINTS)));
            columns.add(new Column(attributes, column.line()));
        }
        // "- sql: текст" и "- sql: {sql: текст}" - обе записи допустимы
        YamlNode sql = body.isScalar() ? body : body.get(SQL);
        return new Change(
                name, scalars(body), columns, body.get(WHERE).text(), sql.text(), sql.exists() ? sql.line() : body.line(),
                sql.text().contains("\n"));
    }

    private Map<String, String> scalars(YamlNode node) {
        Map<String, String> values = new LinkedHashMap<>();
        node.entries().forEach((key, value) -> {
            if (value.isScalar()) {
                values.put(key, value.text());
            }
        });
        return values;
    }

    private void translate(Change change, List<SqlStatements.Statement> statements) {
        String table = change.get(TABLE_NAME);
        switch (change.name()) {
            case "dropTable" -> add(statements, change, "DROP TABLE " + table);
            case "dropColumn" -> dropColumns(change, table, statements);
            case "dropForeignKeyConstraint" -> add(statements, change,
                    "ALTER TABLE " + change.get("baseTableName") + " DROP CONSTRAINT " + change.get("constraintName"));
            case "dropUniqueConstraint" -> add(statements, change,
                    "ALTER TABLE " + table + " DROP CONSTRAINT " + change.get("constraintName"));
            case "dropIndex" -> add(statements, change,
                    "DROP INDEX " + change.get("indexName") + (table.isBlank() ? "" : " ON " + table));
            case "addColumn" -> addColumns(change, table, statements);
            case "createTable" -> add(statements, change, "CREATE TABLE " + table + " (" + definitions(change) + ")");
            case "createIndex" -> add(statements, change,
                    "CREATE " + (TRUE.equalsIgnoreCase(change.get(UNIQUE)) ? "UNIQUE " : "") + "INDEX "
                            + orUnnamed(change.get("indexName")) + " ON " + table + " (" + columnNames(change) + ")");
            case "addForeignKeyConstraint" -> add(statements, change,
                    "ALTER TABLE " + change.get("baseTableName") + " ADD CONSTRAINT "
                            + orUnnamed(change.get("constraintName")) + " FOREIGN KEY (" + change.get("baseColumnNames")
                            + ") REFERENCES " + change.get(REFERENCED_TABLE) + " (" + change.get("referencedColumnNames") + ")"
                            + referentialAction("DELETE", change.get("onDelete"))
                            + referentialAction("UPDATE", change.get("onUpdate")));
            case "addPrimaryKey" -> add(statements, change,
                    "ALTER TABLE " + table + " ADD CONSTRAINT " + orUnnamed(change.get("constraintName"))
                            + " PRIMARY KEY (" + change.get(COLUMN_NAMES) + ")");
            case "addUniqueConstraint" -> add(statements, change,
                    "ALTER TABLE " + table + " ADD CONSTRAINT " + orUnnamed(change.get("constraintName"))
                            + " UNIQUE (" + change.get(COLUMN_NAMES) + ")");
            case "renameColumn" -> add(statements, change,
                    "ALTER TABLE " + table + " RENAME COLUMN " + change.get("oldColumnName") + " TO "
                            + change.get("newColumnName"));
            case "renameTable" -> add(statements, change,
                    "ALTER TABLE " + change.get("oldTableName") + " RENAME TO " + change.get("newTableName"));
            case "modifyDataType" -> add(statements, change,
                    "ALTER TABLE " + table + " ALTER COLUMN " + change.get(COLUMN_NAME) + " TYPE "
                            + change.get("newDataType"));
            case "addNotNullConstraint" -> add(statements, change,
                    "ALTER TABLE " + table + " ALTER COLUMN " + change.get(COLUMN_NAME) + " SET NOT NULL");
            case "dropNotNullConstraint" -> add(statements, change,
                    "ALTER TABLE " + table + " ALTER COLUMN " + change.get(COLUMN_NAME) + " DROP NOT NULL");
            case "update" -> add(statements, change, "UPDATE " + table + " SET " + assignments(change) + whereOf(change));
            case "delete" -> add(statements, change, "DELETE FROM " + table + whereOf(change));
            case SQL -> embeddedSql(change, statements);
            default -> {
                // Остальные изменения (представления, последовательности, процедуры) правила не проверяют
            }
        }
    }

    // Колонка задается атрибутом columnName либо вложенными column
    private void dropColumns(Change change, String table, List<SqlStatements.Statement> statements) {
        List<String> names = new ArrayList<>();
        if (!change.get(COLUMN_NAME).isEmpty()) {
            names.add(change.get(COLUMN_NAME));
        }
        change.columns().forEach(column -> names.add(column.get(NAME)));
        names.forEach(name -> add(statements, change, "ALTER TABLE " + table + " DROP COLUMN " + name));
    }

    private void addColumns(Change change, String table, List<SqlStatements.Statement> statements) {
        for (Column column : change.columns()) {
            String name = column.get(NAME);
            statements.add(new SqlStatements.Statement(
                    "ALTER TABLE " + table + " ADD COLUMN " + name + " " + typeOf(column)
                            + (FALSE.equalsIgnoreCase(column.get(NULLABLE)) ? " NOT NULL" : "")
                            + (column.hasValue() ? " DEFAULT value" : ""),
                    column.line()));
            if (column.references()) {
                add(statements, change, "ALTER TABLE " + table + " ADD CONSTRAINT "
                        + orUnnamed(column.get("foreignKeyName")) + " FOREIGN KEY (" + name + ") REFERENCES "
                        + column.referenced());
            }
            if (isKey(column)) {
                add(statements, change, "ALTER TABLE " + table + " ADD CONSTRAINT " + UNNAMED + " UNIQUE (" + name + ")");
            }
        }
    }

    // Определения колонок в том же виде, что и в CREATE TABLE
    public String definitions(Change change) {
        // Несколько колонок с primaryKey="true" образуют один составной первичный ключ.
        String primary = change.columns().stream()
                .filter(column -> TRUE.equalsIgnoreCase(column.get(PRIMARY_KEY)))
                .map(column -> column.get(NAME))
                .collect(Collectors.joining(", "));
        String columns = change.columns().stream()
                .map(column -> column.get(NAME) + " " + typeOf(column)
                        + (FALSE.equalsIgnoreCase(column.get(NULLABLE))
                        || TRUE.equalsIgnoreCase(column.get(PRIMARY_KEY)) ? " NOT NULL" : "")
                        + (TRUE.equalsIgnoreCase(column.get(UNIQUE)) ? " UNIQUE" : "")
                        + (column.references() ? reference(column) : ""))
                .collect(Collectors.joining(", "));
        return primary.isEmpty() ? columns : columns + ", PRIMARY KEY (" + primary + ")";
    }

    public String reference(Column column) {
        String name = column.get("foreignKeyName");
        return (name.isBlank() ? "" : " CONSTRAINT " + name) + " REFERENCES " + column.referenced();
    }

    private boolean isKey(Column column) {
        return TRUE.equalsIgnoreCase(column.get(PRIMARY_KEY)) || TRUE.equalsIgnoreCase(column.get(UNIQUE));
    }

    private String columnNames(Change change) {
        return change.columns().stream().map(column -> column.get(NAME)).collect(Collectors.joining(", "));
    }

    // <column name="person_id" valueNumeric="user_id"/> -> person_id = ?: значение правилам не нужно, нужна колонка
    private String assignments(Change change) {
        return change.columns().stream().map(column -> column.get(NAME) + " = ?").collect(Collectors.joining(", "));
    }

    private String whereOf(Change change) {
        return change.where().isBlank() ? "" : " WHERE " + change.where().trim();
    }

    private String typeOf(Column column) {
        return column.get(TYPE).isEmpty() ? UNKNOWN_TYPE : column.get(TYPE);
    }

    private String orUnnamed(String name) {
        return name.isEmpty() ? UNNAMED : name;
    }

    public String referentialAction(String operation, String value) {
        return switch (value.strip().toUpperCase(Locale.ROOT)) {
            case "SET NULL", "SET DEFAULT", "NO ACTION", "CASCADE", "RESTRICT" -> " ON " + operation + " " + value.strip();
            default -> "";
        };
    }

    // Текст <sql> разбирается как обычный SQL-файл; строки считаются от строки самого изменения
    private void embeddedSql(Change change, List<SqlStatements.Statement> statements) {
        int firstLine = change.multiline() ? change.line() + 1 : change.line();
        for (SqlStatements.Statement statement : SqlStatements.parse(List.of(change.sql().split("\n", -1)))) {
            statements.add(new SqlStatements.Statement(statement.text(), firstLine + statement.line() - 1));
        }
    }

    private void add(List<SqlStatements.Statement> statements, Change change, String sql) {
        statements.add(new SqlStatements.Statement(sql, change.line()));
    }
}
