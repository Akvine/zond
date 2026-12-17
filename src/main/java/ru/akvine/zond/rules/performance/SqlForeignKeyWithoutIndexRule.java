package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.files.SqlStatements;
import ru.akvine.zond.rules.files.DbSchema;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class SqlForeignKeyWithoutIndexRule extends AbstractContextRule {
    private static final Pattern FOREIGN_KEY = Pattern.compile(
            "(?i)(?:constraint\\s+(\\S+)\\s+)?foreign\\s+key\\s*\\(\\s*([^,)\\s]+)");
    private static final Pattern REFERENCE = Pattern.compile("(?i)(?:constraint\\s+(\\S+)\\s+)?\\breferences\\b");
    private static final Pattern ADD_COLUMN = Pattern.compile(
            "(?i)^add\\s+(?:column\\s+)?(?:if\\s+not\\s+exists\\s+)?(\\S+)\\s+(.+)$");
    private static final Pattern ALTER = Pattern.compile("(?i)^alter\\s+table\\s+(?:if\\s+exists\\s+)?(?:only\\s+)?(\\S+)\\s+(.+)$");

    /** Для составного ключа проверяется первая колонка. Индекс с другой ведущей колонкой не подходит. */
    public record Key(String table, String column, String name, Path file, int line, boolean foreign) {
        public Key rename(String table, String column) {
            return new Key(table, column, name, file, line, foreign);
        }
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
        List<Key> keys = new ArrayList<>();
        DbSchema schema = DbSchema.of(context);
        for (TextFile file : schema.orderedMigrations()) {
            for (SqlStatements.Statement statement : SqlStatements.of(file)) {
                collect(statement, file.path(), keys);
            }
        }
        Set<String> indexed = new HashSet<>();
        for (Key key : keys) {
            if (!key.foreign()) {
                indexed.add(key.table() + "." + key.column());
            }
        }
        return keys.stream().filter(Key::foreign)
                .filter(key -> !indexed.contains(key.table() + "." + key.column()))
                .filter(key -> schema.findDeclaredTable(key.table()).map(table -> !table.isOpaque()).orElse(true))
                .map(key -> violation(key.file(), key.line(),
                        "Внешний ключ по колонке '" + key.table() + "." + key.column() + "' без индекса:"
                                + " соединения по этой колонке и удаление строк из родительской таблицы будут"
                                + " читать таблицу целиком; создайте индекс"))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    public void collect(SqlStatements.Statement statement, Path file, List<Key> keys) {
        String sql = statement.text();
        int line = statement.line();
        for (DbSchema.Change change : DbSchema.changes(sql)) {
            String table = change.table();
            switch (change.kind()) {
                case DROP_TABLE -> keys.removeIf(key -> key.table().equals(table));
                case DROP_COLUMN -> keys.removeIf(key -> key.table().equals(table) && key.column().equals(change.column()));
                case DROP_KEY -> keys.removeIf(key -> (table.isEmpty() || key.table().equals(table))
                        && change.value().equals(key.name()));
                case RENAME_TABLE -> keys.replaceAll(key -> key.table().equals(table)
                        ? key.rename(change.value(), key.column()) : key);
                case RENAME_COLUMN -> keys.replaceAll(key -> key.table().equals(table) && key.column().equals(change.column())
                        ? key.rename(table, change.value()) : key);
                case ADD_UNIQUE, ADD_INDEX -> {
                    String first = change.column().split(",", 2)[0];
                    keys.add(new Key(table, first, change.value(), file, line, false));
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

    public boolean addConstraint(String definition, String table, Path file, int line, List<Key> keys) {
        Matcher foreign = FOREIGN_KEY.matcher(definition);
        if (!foreign.find()) {
            return false;
        }
        String name = foreign.group(1) == null ? null : DbSchema.name(foreign.group(1));
        keys.add(new Key(table, DbSchema.name(foreign.group(2)), name, file, line, true));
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
            keys.add(new Key(table, column, name, file, line, true));
        }
    }
}
