package ru.akvine.zond.rules.files;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Сверяет имена ключей только с таблицами, явно созданными ранее в этом же скрипте или в предыдущих версиях Flyway. */
public final class MigrationKeyChecks {
    private static final String NAME = "([a-zA-Z_][\\w$]*)";
    private static final Pattern CREATE = Pattern.compile("(?i)^create\\s+table\\s+" + NAME + "\\s*\\(");
    private static final Pattern INDEX = Pattern.compile("(?i)\\bon\\s+(?:only\\s+)?" + NAME
            + "(?:\\s+using\\s+\\w+)?\\s*(?=\\()");
    private static final Pattern ADD_KEY = Pattern.compile("(?i)^alter\\s+table\\s+" + NAME
            + "\\s+add\\s+(?:constraint\\s+\\S+\\s+)?(?:foreign\\s+key|primary\\s+key|unique)"
            + "\\s*(?=\\()");
    private static final Pattern REFERENCES = Pattern.compile("(?i)\\breferences\\s+" + NAME + "\\s*(?=\\()");
    private static final Pattern SESSION_CHANGE = Pattern.compile("(?i)^(?:use|set|do|exec|execute|call|begin)\\b");
    private final Set<String> created = new HashSet<>();

    public List<String> inspect(String statement, DbSchema schema, List<DbSchema.Change> changes) {
        if (changes.isEmpty()) {
            if (SESSION_CHANGE.matcher(statement).find()) {
                created.clear();
            }
            return List.of();
        }
        DbSchema.Change first = changes.getFirst();
        List<String> problems = new ArrayList<>();
        switch (first.kind()) {
            case CREATE_TABLE -> {
                String ddl = DbSchema.ddl(statement);
                Matcher create = CREATE.matcher(ddl);
                if (create.find() && !first.opaque()) {
                    verify(ddl, REFERENCES.matcher(ddl), schema, problems);
                    created.add(first.table());
                } else {
                    created.remove(first.table());
                }
            }
            case DROP_TABLE, RENAME_TABLE -> changes.forEach(change -> created.remove(change.table()));
            case ADD_INDEX, ADD_UNIQUE, ADD_FOREIGN_KEY -> {
                String ddl = DbSchema.ddl(statement);
                if (statement.regionMatches(true, 0, "create", 0, 6)) {
                    verify(ddl, INDEX.matcher(ddl), schema, problems);
                } else if (DbSchema.splitTopLevel(ddl).size() == 1) {
                    verify(ddl, ADD_KEY.matcher(ddl), schema, problems);
                    verify(ddl, REFERENCES.matcher(ddl), schema, problems);
                }
            }
            default -> {
                // ADD, DROP и RENAME COLUMN применяются в DbSchema после проверки текущего оператора.
            }
        }
        return problems;
    }

    public void verify(String statement, Matcher key, DbSchema schema, List<String> problems) {
        while (key.find()) {
            String name = DbSchema.name(key.group(1));
            if (!created.contains(name)) {
                continue;
            }
            DbSchema.Table table = schema.findDeclaredTable(name).orElse(null);
            if (table == null || table.isOpaque() || table.columns().isEmpty()) {
                continue;
            }
            for (String column : TableDefinitionChecks.keyColumns(statement.substring(key.end()))) {
                if (table.findDeclaredColumn(column).isEmpty()) {
                    problems.add("В таблице '" + name + "' на момент создания ключа или индекса нет колонки '"
                            + column + "'");
                }
            }
        }
    }
}
