package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.SqlLexer;
import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.PostgresWrites.Target;
import ru.akvine.zond.rules.support.sql.RelationalQueries.Kind;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** Вывод индекса-арбитра и повтор ключа в VALUES. Значения из параметров JDBC не считаются константами. */
public final class PostgresUpserts {
    private static final int MAX_TUPLES = 2_048;
    private static final int MAX_COLUMNS = 64;
    private static final Set<String> NUMERIC = Set.of("smallint", "int", "integer", "bigint", "int2", "int4", "int8",
            "serial", "bigserial", "smallserial", "numeric", "decimal");

    private final SqlTokens sql;
    private final String text;
    private final Target target;
    private final BiConsumer<Kind, String> findings;

    private PostgresUpserts(SqlTokens sql, String text, Target target, BiConsumer<Kind, String> findings) {
        this.sql = sql;
        this.text = text;
        this.target = target;
        this.findings = findings;
    }

    public static void inspect(SqlTokens sql, String text, Target target, int conflict,
                               BiConsumer<Kind, String> findings) {
        int action = sql.find(conflict + 1, 0, "do");
        if (action < 0) {
            return;
        }
        boolean update = sql.is(action + 1, "update");
        if (action == conflict + 1 && update) {
            findings.accept(Kind.CONFLICT_KEY, "Для DO UPDATE задайте список ключевых колонок "
                    + "или ON CONSTRAINT с именем ограничения.");
            return;
        }
        if (target.table() == null || !sql.is(conflict + 1, "(") || sql.close(conflict + 1) != action - 1) {
            // Для частичного индекса условие сопоставляется сервером, одного списка колонок недостаточно.
            return;
        }
        PostgresUpserts analysis = new PostgresUpserts(sql, text, target, findings);
        List<String> key = analysis.columns(conflict + 1);
        if (key.isEmpty() || key.stream().anyMatch(name -> target.table().findDeclaredColumn(name).isEmpty())) {
            return;
        }
        if (!target.table().hasConflictKey(key)) {
            findings.accept(Kind.CONFLICT_KEY, "В видимой схеме «" + target.name()
                    + "» не найден полный уникальный ключ по " + String.join(", ", key)
                    + ". Для частичного индекса проверьте предикат, для составного — набор колонок.");
        } else if (update && sql.find(action + 2, 0, "where") < 0) {
            analysis.duplicates(key, conflict - 1);
        }
    }

    private List<String> columns(int open) {
        if (!sql.is(open, "(")) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (QuerySpan piece : new QuerySpan(open + 1, sql.close(open)).items(sql)) {
            if (piece.size() != 1 || !sql.identifier(piece.start()) || sql.tokens().get(piece.start()).quoted()
                    || names.size() == MAX_COLUMNS) {
                return List.of();
            }
            names.add(sql.name(piece.start()));
        }
        return names;
    }

    private void duplicates(List<String> key, int end) {
        int start = target.after();
        List<String> columns;
        if (sql.is(start, "(")) {
            columns = columns(start);
            start = sql.close(start) + 1;
        } else {
            columns = target.table().columns().stream().map(DbSchema.Column::name).toList();
        }
        if (!sql.is(start, "values") || columns.size() > MAX_COLUMNS || !columns.containsAll(key)) {
            return;
        }
        Map<Integer, DbSchema.Column> positions = new HashMap<>();
        for (String name : key) {
            DbSchema.Column column = target.table().findDeclaredColumn(name).orElse(null);
            if (column == null) {
                return;
            }
            positions.put(columns.indexOf(name), column);
        }
        Set<List<String>> seen = new HashSet<>();
        int count = 0;
        for (int i = start + 1; i < end && sql.is(i, "("); i = sql.close(i) + 2) {
            if (++count > MAX_TUPLES) {
                return;
            }
            List<QuerySpan> values = new QuerySpan(i + 1, sql.close(i)).items(sql);
            List<String> tuple = tuple(values, positions);
            if (!tuple.isEmpty() && !seen.add(tuple)) {
                findings.accept(Kind.UPSERT_REPEAT, "Несколько строк VALUES передают одинаковый ключ ("
                        + String.join(", ", key) + "). Для DO UPDATE оставьте одну строку на ключ в каждом INSERT.");
                return;
            }
        }
    }

    private List<String> tuple(List<QuerySpan> values, Map<Integer, DbSchema.Column> positions) {
        List<String> result = new ArrayList<>(positions.size());
        for (Map.Entry<Integer, DbSchema.Column> position : positions.entrySet()) {
            if (position.getKey() >= values.size()) {
                return List.of();
            }
            String constant = literal(values.get(position.getKey()), position.getValue().type());
            if (constant == null) {
                return List.of();
            }
            result.add(constant);
        }
        return result;
    }

    private String literal(QuerySpan value, String type) {
        int first = value.start();
        if (value.size() == 1 && sql.is(first, "?")) {
            int offset = sql.tokens().get(first).start();
            if (text.charAt(offset) == '\'') {
                int end = SqlLexer.quotedEnd(text, offset, '\'');
                return end > offset ? text.substring(offset, end) : null;
            }
        }
        if (type == null || !NUMERIC.contains(type)) {
            return null;
        }
        if (value.size() == 2 && (sql.is(first, "-") || sql.is(first, "+"))) {
            first++;
        }
        if (first + 1 != value.end() || !sql.symbol(first).matches("[0-9]{1,18}")) {
            return null;
        }
        long numeric = Long.parseLong(sql.symbol(first));
        return Long.toString(sql.is(value.start(), "-") ? -numeric : numeric);
    }
}
