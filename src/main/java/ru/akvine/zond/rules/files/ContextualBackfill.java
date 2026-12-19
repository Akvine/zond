package ru.akvine.zond.rules.files;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Инициализация нового поля в соседних наборах Liquibase с разными контекстами запуска. */
public final class ContextualBackfill {
    private static final Pattern ADD = Pattern.compile("(?i)^alter table (\\w+(?:\\.\\w+)*) add ");
    private static final Pattern INDEX = Pattern.compile("(?i)^create (?:unique )?index\\b");
    private static final Pattern VALUE = Pattern.compile(
            "(?i)^update (\\w+(?:\\.\\w+)*) set (\\w+)\\s*=\\s*(?:'[^']*'|[+-]?\\d+|true|false)$");
    private final Set<String> contexts = new HashSet<>();
    private String table;
    private String column;

    public boolean accept(String sql, String condition, boolean firstInBatch) {
        if (table != null && !firstInBatch && INDEX.matcher(sql).find()) {
            return false;
        }
        if (table != null && firstInBatch && !condition.isBlank()) {
            Matcher update = VALUE.matcher(sql);
            if (update.matches() && table.equalsIgnoreCase(update.group(1))
                    && column.equalsIgnoreCase(update.group(2)) && contexts.add(condition)) {
                return true;
            }
        }
        reset();
        Matcher add = ADD.matcher(sql);
        if (add.find() && !sql.toLowerCase(Locale.ROOT).contains("if not exists")) {
            List<DbSchema.AddedColumn> columns = DbSchema.addedColumns(sql);
            if (columns.size() == 1) {
                table = add.group(1);
                column = columns.getFirst().column();
            }
        }
        return false;
    }

    public void reset() {
        table = null;
        column = null;
        contexts.clear();
    }
}
