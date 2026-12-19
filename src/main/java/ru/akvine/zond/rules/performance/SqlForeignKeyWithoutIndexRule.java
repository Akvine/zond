package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.MigrationPlan;
import ru.akvine.zond.rules.files.JdbcDatabases;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.SqlTokens;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class SqlForeignKeyWithoutIndexRule extends AbstractContextRule {
    private static final Set<String> DATASOURCE_URLS = Set.of("spring.datasource.url", "spring.datasource.jdbc-url");
    private static final Pattern FOREIGN_KEY = Pattern.compile(
            "(?i)(?:constraint\\s+(\\S+)\\s+)?foreign\\s+key\\s*\\(([^)]+)\\)");
    private static final Pattern ENGINE = Pattern.compile("(?i)\\)\\s*engine\\s*=?\\s*innodb\\b");
    private static final Pattern ACTION = Pattern.compile("(?i)\\bon (?:delete|update) (?:cascade|set null|set default)\\b");
    private static final Pattern REFERENCE = Pattern.compile("(?i)(?:constraint\\s+(\\S+)\\s+)?\\breferences\\b");
    private static final Pattern ADD_COLUMN = Pattern.compile(
            "(?i)^add\\s+(?:column\\s+)?(?:if\\s+not\\s+exists\\s+)?(\\S+)\\s+(.+)$");
    private static final Pattern ALTER = Pattern.compile("(?i)^alter\\s+table\\s+(?:if\\s+exists\\s+)?(?:only\\s+)?(\\S+)\\s+(.+)$");

    /** Составной FK может быть покрыт индексом с теми же колонками в другом порядке. */
    public record Key(String table, List<String> columns, String name, Path file, int line, boolean foreign, String action) {
        public Key renameTable(String replacement) {
            return new Key(replacement, columns, name, file, line, foreign, action);
        }

        public Key renameColumn(String from, String to) {
            List<String> renamed = columns.stream().map(column -> column.equals(from) ? to : column).toList();
            return new Key(table, renamed, name, file, line, foreign, action);
        }

        public boolean covered(Map<String, List<List<String>>> indexed) {
            if (indexed.containsKey(table + "." + columns.getFirst())) {
                return true;
            }
            for (int position = 1; position < columns.size(); position++) {
                for (List<String> index : indexed.getOrDefault(table + "." + columns.get(position), List.of())) {
                    if (index.size() >= columns.size() && index.subList(0, columns.size()).containsAll(columns)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    public Key foreign(String table, List<String> columns, String name, Path file, int line, String definition) {
        Matcher action = ACTION.matcher(definition);
        String effect = action.find() ? action.group().toUpperCase(Locale.ROOT) : "";
        return new Key(table, columns, name, file, line, true, effect);
    }

    @Override
    public String code() {
        return RuleCodes.SQL_FOREIGN_KEY_WITHOUT_INDEX_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует миграции (SQL и журналы Liquibase) и ищет внешние ключи, по колонке которых нет индекса";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        DbSchema schema = DbSchema.of(context);
        if (schema.orderedMigrations().isEmpty() || usesOnlyH2(context)) {
            return List.of();
        }
        List<Key> keys = new ArrayList<>();
        Set<String> implicit = new HashSet<>();
        for (MigrationPlan.Script script : schema.scripts()) {
            for (SqlStatements.Statement statement : script.statements()) {
                collect(statement, script.file().path(), keys, implicit);
            }
        }
        Map<String, List<List<String>>> indexed = new HashMap<>();
        for (Key key : keys) {
            if (!key.foreign()) {
                String first = key.table() + "." + key.columns().getFirst();
                indexed.computeIfAbsent(first, ignored -> new ArrayList<>()).add(key.columns());
            }
        }
        Set<String> candidates = new HashSet<>();
        List<Key> missing = new ArrayList<>();
        for (Key key : keys) {
            if (key.foreign() && !implicit.contains(key.table()) && !key.covered(indexed)
                    && schema.findDeclaredTable(key.table()).map(table -> !table.isOpaque()).orElse(true)) {
                missing.add(key);
                key.columns().forEach(column -> candidates.add(key.table() + "." + column));
            }
        }
        if (missing.isEmpty()) {
            return List.of();
        }
        ForeignKeyUsage usage = new ForeignKeyUsage(context, candidates);
        return missing.stream().map(key -> describe(key, usage)).toList();
    }

    public Violation describe(Key key, ForeignKeyUsage usage) {
        String columns = key.table() + "." + String.join(", " + key.table() + ".", key.columns());
        String prefix = "В миграциях нет индекса с ведущей колонкой внешнего ключа '" + columns + "'. ";
        Optional<ForeignKeyUsage.Site> site = key.columns().stream()
                .flatMap(column -> usage.find(key.table(), column).stream()).reduce(ForeignKeyUsage.Site::preferred);
        String evidence = site.map(hit -> "Условие по этой связи найдено в " + hit.location() + ". ").orElse("");
        boolean alternative = site.filter(ForeignKeyUsage.Site::otherIndex).isPresent();
        if (alternative) {
            evidence += "Запрос также фильтрует по колонке с ведущим индексом. ";
        }
        if (!key.action().isEmpty()) {
            evidence += "Действие " + key.action() + " требует поиска дочерних строк. ";
        }
        if (evidence.isEmpty()) {
            return violation(key.file(), key.line(), prefix + "Проверьте необходимость индекса, если по этой связи"
                    + " ищут дочерние строки, удаляют родителя или изменяют его ключ.")
                    .withConfidence(Confidence.SUSPICION);
        }
        return violation(key.file(), key.line(), prefix + evidence + "Оцените план запроса и объём таблицы.")
                .withConfidence(alternative && key.action().isEmpty() ? Confidence.SUSPICION : Confidence.PROBABLE);
    }

    /** H2 создаёт недостающий индекс при объявлении внешнего ключа. Тестового профиля для такого вывода мало. */
    public boolean usesOnlyH2(ScanContext context) {
        boolean configured = false;
        for (ConfigFile file : context.configFiles()) {
            for (ConfigProperty property : file.productionProperties()) {
                if (!DATASOURCE_URLS.contains(property.key())) {
                    continue;
                }
                if (!property.value().startsWith("jdbc:h2:")) {
                    return false;
                }
                configured = true;
            }
        }
        return configured && JdbcDatabases.of(context).equals(Set.of("h2"));
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    public void collect(SqlStatements.Statement statement, Path file, List<Key> keys, Set<String> implicit) {
        String sql = statement.text();
        int line = statement.line();
        for (DbSchema.Change change : DbSchema.changes(sql)) {
            String table = change.table();
            switch (change.kind()) {
                case CREATE_TABLE -> {
                    if (ENGINE.matcher(SqlLexer.mask(sql)).find()) {
                        implicit.add(table);
                    } else {
                        implicit.remove(table);
                    }
                }
                case DROP_TABLE -> {
                    keys.removeIf(key -> key.table().equals(table));
                    implicit.remove(table);
                }
                case DROP_COLUMN -> keys.removeIf(key -> key.table().equals(table) && key.columns().contains(change.column()));
                case DROP_KEY -> keys.removeIf(key -> (table.isEmpty() || key.table().equals(table))
                        && change.value().equals(key.name()));
                case RENAME_TABLE -> {
                    if (implicit.remove(table)) {
                        implicit.add(change.value());
                    }
                    keys.replaceAll(key -> key.table().equals(table) ? key.renameTable(change.value()) : key);
                }
                case RENAME_COLUMN -> keys.replaceAll(key -> key.table().equals(table) && key.columns().contains(change.column())
                        ? key.renameColumn(change.column(), change.value()) : key);
                case ADD_UNIQUE, ADD_INDEX -> {
                    if (!change.column().isBlank() && supportsPlainLookup(sql)) {
                        keys.add(new Key(table, List.of(change.column().split(",")), change.value(), file, line, false, ""));
                    }
                }
                default -> {
                    // В именованных внешних ключах нужны имена ограничений из исходного DDL.
                }
            }
        }
        if (sql.regionMatches(true, 0, "create", 0, 6)) {
            DbSchema.definitionOf(sql).filter(table -> !table.opaque()).ifPresent(table -> {
                for (String part : table.parts()) {
                    String definition = part.trim();
                    if (DbSchema.isConstraint(definition)) {
                        addConstraint(definition, table.table(), file, line, keys);
                    } else {
                        addColumn(definition, table.table(), file, line, keys);
                    }
                }
            });
        } else if (sql.regionMatches(true, 0, "alter", 0, 5)) {
            Matcher alter = ALTER.matcher(DbSchema.ddl(sql));
            if (alter.matches()) {
                String table = DbSchema.name(alter.group(1));
                for (String action : DbSchema.actions(alter.group(2))) {
                    if (addConstraint(action, table, file, line, keys)) {
                        continue;
                    }
                    Matcher column = ADD_COLUMN.matcher(action);
                    if (column.matches()) {
                        addColumn(column.group(1) + " " + column.group(2), table, file, line, keys);
                    }
                }
            }
        }
    }

    /** Индекс по выражению в первой позиции не обслуживает обычное равенство с колонкой FK. */
    public boolean supportsPlainLookup(String statement) {
        if (!statement.regionMatches(true, 0, "create", 0, 6)
                || statement.regionMatches(true, 0, "create table", 0, 12)) {
            return true;
        }
        SqlTokens sql = SqlTokens.parse(statement);
        int start = sql.is(1, "unique") ? 2 : 1;
        if (!sql.is(start, "index")) {
            return true;
        }
        int on = sql.find(start + 1, 0, "on");
        int open = sql.find(on + 1, 0, "(");
        int first = open + 1;
        while (sql.is(first, "(")) {
            first++;
        }
        if (open < 0 || sql.is(first + 1, "(")) {
            return false;
        }
        int where = sql.find(open + 1, 0, "where");
        if (where < 0) {
            return true;
        }
        // Фильтр по другой колонке исключает часть дочерних строк. NULL по самому FK не участвует в равенстве.
        int predicate = where + 1;
        while (sql.is(predicate, "(")) {
            predicate++;
        }
        int tail = predicate + 4;
        while (sql.is(tail, ")")) {
            tail++;
        }
        return sql.name(predicate).equals(sql.name(first)) && sql.is(predicate + 1, "is")
                && sql.is(predicate + 2, "not") && sql.is(predicate + 3, "null") && tail == sql.size();
    }

    public boolean addConstraint(String definition, String table, Path file, int line, List<Key> keys) {
        Matcher foreign = FOREIGN_KEY.matcher(definition);
        if (!foreign.find()) {
            return false;
        }
        String name = foreign.group(1) == null ? null : DbSchema.name(foreign.group(1));
        List<String> columns = DbSchema.splitTopLevel(foreign.group(2)).stream()
                .map(String::strip).map(DbSchema::name).toList();
        if (!columns.isEmpty()) {
            keys.add(foreign(table, columns, name, file, line, definition));
        }
        return true;
    }

    public void addColumn(String definition, String table, Path file, int line, List<Key> keys) {
        int end = DbSchema.nameEnd(definition);
        if (end < 0) {
            return;
        }
        Matcher reference = REFERENCE.matcher(definition.substring(end));
        if (reference.find()) {
            String name = reference.group(1) == null ? null : DbSchema.name(reference.group(1));
            String column = DbSchema.name(definition.substring(0, end));
            keys.add(foreign(table, List.of(column), name, file, line, definition));
        }
    }
}
