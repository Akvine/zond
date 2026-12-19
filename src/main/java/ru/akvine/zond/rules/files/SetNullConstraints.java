package ru.akvine.zond.rules.files;

import ru.akvine.zond.rules.support.SqlTokens;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Учитывает активные внешние ключи и явно заданные NOT NULL в порядке применения миграций. */
public final class SetNullConstraints {
    private static final Pattern CREATE = Pattern.compile("(?i)^create (?:unlogged )?table (?:if not exists )?([^ (]+)");
    private static final Pattern ALTER = Pattern.compile("(?i)^alter table (?:if exists )?(?:only )?([^ ]+) (.+)$");
    private static final Pattern DROP = Pattern.compile("(?i)^drop table (?:if exists )?(.+?)(?: cascade| restrict)?$");
    private static final Pattern SWITCH_SCHEMA = Pattern.compile(
            "(?i)^(?:use |set (?:local |session )?(?:search_path|schema)\\b|alter session set current_schema\\b)");
    private static final Pattern ADD = Pattern.compile("(?i)^add (?:column )?(?:if not exists )?");
    private static final Pattern REDEFINE = Pattern.compile("(?i)^(modify|alter) (?:column )?(\\S+) (.+)$");
    private static final Pattern RENAME = Pattern.compile("(?i)^rename to ([^ ]+)$");
    private static final Pattern MODIFY_GROUP = Pattern.compile("(?i)^modify\\s*\\((.+)\\)$");
    private static final Pattern NULL = Pattern.compile("(?i)\\bnull\\b");

    public record Conflict(Path file, int line, String action, String column) {
    }

    public record Reference(Path file, int line, String constraint, String action, List<String> columns, List<String> targets) {
        public Reference rename(String from, String to) {
            return new Reference(file, line, constraint, action, renamed(columns, from, to), renamed(targets, from, to));
        }

        public List<String> renamed(List<String> names, String from, String to) {
            return names.stream().map(name -> name.equals(from) ? to : name).toList();
        }
    }

    private final Map<String, Table> tables = new LinkedHashMap<>();

    public void apply(Path file, SqlStatements.Statement statement) {
        String sql = statement.text();
        Matcher create = CREATE.matcher(sql);
        Matcher alter = ALTER.matcher(sql.regionMatches(true, 0, "alter ", 0, 6) ? DbSchema.ddl(sql) : sql);
        Matcher drop = DROP.matcher(sql);
        if (create.find()) {
            String name = TableDefinitionChecks.identifier(create.group(1));
            tables.remove(name);
            DbSchema.definitionOf(sql).filter(definition -> !definition.opaque()).ifPresent(definition -> {
                Table table = new Table();
                for (String part : definition.parts()) {
                    table.declare(file, statement.line(), part.strip());
                }
                tables.put(name, table);
            });
        } else if (alter.matches()) {
            String name = TableDefinitionChecks.identifier(alter.group(1));
            Table table = tables.get(name);
            if (table != null) {
                for (String action : DbSchema.actions(alter.group(2))) {
                    Matcher rename = RENAME.matcher(action);
                    if (rename.matches()) {
                        tables.remove(name);
                        name = TableDefinitionChecks.identifier(rename.group(1));
                        tables.put(name, table);
                    } else {
                        table.alter(file, statement.line(), name, action);
                    }
                }
            }
        } else if (drop.matches()) {
            for (String name : DbSchema.splitTopLevel(drop.group(1))) {
                tables.remove(TableDefinitionChecks.identifier(name.strip()));
            }
        } else if (SWITCH_SCHEMA.matcher(sql).find()) {
            tables.clear();
        }
    }

    public List<Conflict> conflicts(DbSchema schema) {
        List<Conflict> problems = new ArrayList<>();
        tables.forEach((name, table) -> schema.findDeclaredTable(name)
                .filter(declaration -> !declaration.isOpaque())
                .ifPresent(declaration -> table.check(name, declaration, problems)));
        return problems;
    }

    public static final class Table {
        private final Map<String, String> mandatory = new HashMap<>();
        private final List<Reference> references = new ArrayList<>();

        public void declare(Path file, int line, String definition) {
            if (!NULL.matcher(definition).find()) {
                return;
            }
            SqlTokens sql = SqlTokens.parse(definition);
            if (!sql.identifier(0)) {
                return;
            }
            boolean inline = !DbSchema.isConstraint(definition);
            if (inline) {
                rememberNullability(sql.tokens().getFirst().value(), sql);
            }
            int reference = sql.find(0, 0, "references");
            if (reference < 0 || !sql.identifier(reference + 1)) {
                return;
            }
            int foreign = sql.find(0, 0, "foreign");
            if (!inline && (foreign < 0 || !sql.is(foreign + 1, "key"))) {
                return;
            }
            List<String> columns = inline ? List.of(sql.tokens().getFirst().value()) : columnList(sql, foreign + 2);
            if (columns.isEmpty()) {
                return;
            }
            String constraint = constraintBefore(sql, inline ? reference : foreign);
            for (int index = reference + 2; index < sql.size(); index++) {
                if (sql.depth(index) != 0 || !sql.is(index, "on")
                        || !(sql.is(index + 1, "delete") || sql.is(index + 1, "update"))
                        || !sql.is(index + 2, "set") || !sql.is(index + 3, "null")) {
                    continue;
                }
                // В составном ключе SET NULL (owner_id) не меняет остальные колонки, например tenant_id.
                List<String> targets = sql.is(index + 4, "(") ? columnList(sql, index + 4) : columns;
                if (!targets.isEmpty() && columns.containsAll(targets)) {
                    String action = "ON " + sql.symbol(index + 1).toUpperCase(Locale.ROOT) + " SET NULL";
                    references.add(new Reference(file, line, constraint, action, columns, targets));
                }
            }
        }

        public void rememberNullability(String column, SqlTokens sql) {
            mandatory.remove(column);
            int index = sql.find(0, 0, "not");
            if (index >= 0 && sql.is(index + 1, "null")) {
                mandatory.put(column, constraintBefore(sql, index));
            }
        }

        public String constraintBefore(SqlTokens sql, int index) {
            return sql.is(index - 2, "constraint") && sql.identifier(index - 1) ? sql.name(index - 1) : "";
        }

        public List<String> columnList(SqlTokens sql, int open) {
            int end = sql.close(open);
            if (end < 0 || (end - open) % 2 != 0) {
                return List.of();
            }
            List<String> names = new ArrayList<>();
            for (int index = open + 1; index < end; index += 2) {
                if (!sql.identifier(index) || index > open + 1 && !sql.is(index - 1, ",")) {
                    return List.of();
                }
                names.add(sql.tokens().get(index).value());
            }
            return names;
        }

        public void alter(Path file, int line, String table, String action) {
            Matcher add = ADD.matcher(action);
            if (add.find()) {
                declare(file, line, action.substring(add.end()));
                return;
            }
            Matcher group = MODIFY_GROUP.matcher(action);
            if (group.matches()) {
                for (String part : DbSchema.splitTopLevel(group.group(1))) {
                    redefine("MODIFY " + part.strip());
                }
                return;
            }
            if (redefine(action)) {
                return;
            }
            for (DbSchema.Change change : DbSchema.changes("ALTER TABLE " + table + " " + action)) {
                String column = change.column();
                switch (change.kind()) {
                    case DROP_COLUMN -> {
                        mandatory.remove(column);
                        references.removeIf(key -> key.columns().contains(column));
                    }
                    case DROP_KEY -> {
                        boolean droppedNotNull = mandatory.values().removeIf(change.value()::equals);
                        boolean droppedReference = references.removeIf(key -> key.constraint().equals(change.value()));
                        if (!droppedNotNull && !droppedReference) {
                            // Неизвестное имя могло быть назначено СУБД безымянному внешнему ключу.
                            references.removeIf(key -> key.constraint().isEmpty());
                        }
                    }
                    case RENAME_COLUMN -> {
                        if (mandatory.containsKey(column)) {
                            mandatory.put(change.value(), mandatory.remove(column));
                        }
                        references.replaceAll(key -> key.rename(column, change.value()));
                    }
                    case DROP_NOT_NULL, CHANGE_TYPE -> mandatory.remove(column);
                    default -> {
                        // Ключи и индексы, не изменяющие обязательность, не влияют на проверку.
                    }
                }
            }
        }

        public boolean redefine(String action) {
            Matcher redefine = REDEFINE.matcher(action);
            if (!redefine.matches()) {
                return false;
            }
            SqlTokens name = SqlTokens.parse(redefine.group(2));
            if (!name.identifier(0)) {
                return false;
            }
            String column = name.tokens().getFirst().value();
            SqlTokens sql = SqlTokens.parse(redefine.group(3));
            if (sql.is(0, "set") && sql.is(1, "default") || sql.is(0, "drop") && sql.is(1, "default")) {
                // DEFAULT NULL не снимает NOT NULL, даже когда действия записаны рядом.
                return true;
            }
            if (sql.is(0, "drop") && sql.is(1, "not") && sql.is(2, "null")) {
                mandatory.remove(column);
            } else if (redefine.group(1).equalsIgnoreCase("modify") || sql.find(0, 0, "null") >= 0) {
                rememberNullability(column, sql);
            }
            return true;
        }

        public void check(String table, DbSchema.Table schema, List<Conflict> problems) {
            for (Reference key : references) {
                if (key.columns().stream().anyMatch(name -> schema.findDeclaredColumn(name).isEmpty())) {
                    continue;
                }
                for (String column : key.targets()) {
                    if (mandatory.containsKey(column)) {
                        problems.add(new Conflict(key.file(), key.line(), key.action(), table + "." + column));
                    }
                }
            }
        }
    }
}
