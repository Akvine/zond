package ru.akvine.zond.rules.files;

import ru.akvine.zond.rules.support.SqlLexer;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** История потенциально незаполненных колонок. Храним координаты операций, без значений из строк таблиц. */
public final class MigrationRows {
    private static final Pattern RENAME = Pattern.compile(
            "(?i)^alter table \\S+ rename (?:column )?(\\w+) to (\\w+)$");
    private static final Pattern MOVE = Pattern.compile("(?i)^alter table \\S+ rename to (\\w+)$");
    private static final Pattern WHERE = Pattern.compile("(?i)\\bwhere\\b");
    private static final Pattern NULL_FILTER = Pattern.compile("(?i)^\\s*(\\w+) is null\\s*$");
    private static final Pattern ASSIGN = Pattern.compile("(?i)^\\s*(\\w+)\\s*=\\s*(.*)$");
    private static final Pattern INSERT = Pattern.compile(
            "(?i)^insert into \\S+?\\s*(?:\\([^()]*\\)\\s*)?values\\s*\\(");

    public record Origin(Path file, int line, String condition) {
        public String location() {
            return file.getFileName() + ":" + line;
        }
    }

    private final Map<String, Map<String, Origin>> pending = new HashMap<>();
    private final Map<String, Origin> insertions = new HashMap<>();

    public void add(String table, String column, Origin origin) {
        pending.computeIfAbsent(table, ignored -> new HashMap<>()).put(column, origin);
    }

    public Origin missing(String table, String column, String condition) {
        Origin origin = pending.getOrDefault(table, Map.of()).get(column.toLowerCase(Locale.ROOT));
        if (origin != null && (origin.condition().isEmpty() || origin.condition().equals(condition))) {
            return origin;
        }
        return null;
    }

    public Origin inserted(String table) {
        return insertions.get(table);
    }

    public void remove(String table, String column) {
        Map<String, Origin> columns = pending.get(table);
        if (columns != null) {
            columns.remove(column.toLowerCase(Locale.ROOT));
            if (columns.isEmpty()) {
                pending.remove(table);
            }
        }
    }

    public void remove(String table) {
        pending.remove(table);
        insertions.remove(table);
    }

    public void reset() {
        pending.clear();
        insertions.clear();
    }

    public void filled(String qualified) {
        int dot = qualified.lastIndexOf('.');
        if (dot > 0) {
            remove(qualified.substring(0, dot), qualified.substring(dot + 1));
        }
    }

    public void write(String sql, String table, Origin site) {
        if (sql.regionMatches(true, 0, "insert into ", 0, 12)) {
            if (site.condition().isBlank() && INSERT.matcher(sql).find()) {
                insertions.put(table, site);
            }
            return;
        }
        if (sql.regionMatches(true, 0, "update ", 0, 7)) {
            update(sql, table);
            return;
        }
        Matcher column = RENAME.matcher(sql);
        if (column.matches()) {
            String previous = column.group(1).toLowerCase(Locale.ROOT);
            Origin old = pending.getOrDefault(table, Map.of()).get(previous);
            remove(table, previous);
            if (old != null && site.condition().isEmpty()) {
                add(table, column.group(2).toLowerCase(Locale.ROOT), old);
            }
            return;
        }
        Matcher move = MOVE.matcher(sql);
        if (move.matches() && site.condition().isEmpty()) {
            String target = table.substring(0, table.lastIndexOf('.') + 1) + move.group(1).toLowerCase(Locale.ROOT);
            remove(target);
            if (pending.containsKey(table)) {
                pending.put(target, pending.remove(table));
            }
            if (insertions.containsKey(table)) {
                insertions.put(target, insertions.remove(table));
            }
            return;
        }
        remove(table);
    }

    public void update(String sql, String table) {
        if (!pending.containsKey(table)) {
            return;
        }
        String masked = SqlLexer.maskLiterals(sql);
        int start = masked.toLowerCase(Locale.ROOT).indexOf(" set ");
        if (start < 0) {
            pending.remove(table);
            return;
        }
        String assignments = masked.substring(start + 5);
        Matcher where = WHERE.matcher(assignments);
        String onlyNulls = "";
        if (where.find()) {
            Matcher filter = NULL_FILTER.matcher(assignments.substring(where.end()));
            if (!filter.matches()) {
                // Частичное заполнение не гарантирует, что среди старых строк уже нет NULL.
                return;
            }
            onlyNulls = filter.group(1);
            assignments = assignments.substring(0, where.start());
        }
        for (String part : DbSchema.splitTopLevel(assignments)) {
            Matcher assignment = ASSIGN.matcher(part);
            if (!assignment.matches()) {
                pending.remove(table);
                return;
            }
            String column = assignment.group(1);
            String value = assignment.group(2).strip();
            if ((onlyNulls.isEmpty() || column.equalsIgnoreCase(onlyNulls))
                    && !value.equalsIgnoreCase("null") && !value.equalsIgnoreCase(column)) {
                remove(table, column);
            }
        }
    }
}
