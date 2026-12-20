package ru.akvine.zond.rules.support;

import ru.akvine.zond.rules.files.DbSchema;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Форма одной строки внешнего SELECT. Неизвестная метка не мешает проверять число столбцов. */
public record SqlProjection(List<Column> columns, boolean fixedWidth) {
    private static final Set<String> END = Set.of(
            "from", "where", "into", "group", "having", "order", "limit", "offset", "fetch",
            "union", "except", "intersect", "window", "qualify", "for", ";");
    private static final Set<String> AGGREGATES = Set.of("min", "max", "sum", "avg", "count", "bool_and", "bool_or");
    private static final Set<String> NOT_ALIAS = Set.of(
            "end", "null", "true", "false", "then", "else", "when", "and", "or", "is", "not",
            "time", "zone", "collate", "interval", "day", "month", "year");

    public record Column(String label, String source, String type, String nullableAggregate) {
        public boolean named() {
            return !label.isEmpty();
        }
    }

    public static Optional<SqlProjection> select(String query, DbSchema schema) {
        SqlTokens sql = SqlTokens.parse(query);
        int select = sql.command();
        if (!sql.singleStatement() || !sql.is(select, "select") || sql.depth(select) != 0
                || query.contains("#{") || query.contains("${") || query.contains("%s")) {
            return Optional.empty();
        }
        int start = select + 1;
        if (sql.is(start, "distinct") || sql.is(start, "all")) {
            start++;
        }
        if (sql.is(start, "on") && sql.is(start + 1, "(")) {
            start = sql.close(start + 1) + 1;
        }
        if (start <= 0 || sql.is(start, "top") || sql.is(start, "into")) {
            return Optional.empty();
        }
        int end = start;
        while (end < sql.size() && !(sql.depth(end) == 0 && END.contains(sql.symbol(end)))) {
            end++;
        }
        if (sql.is(end, "into")) {
            return Optional.empty();
        }
        boolean combined = sql.find(end, 0, "union") >= 0 || sql.find(end, 0, "intersect") >= 0
                || sql.find(end, 0, "except") >= 0;
        Map<String, DbSchema.Table> tables = combined ? Map.of() : tables(sql, end, schema);
        boolean grouped = combined || sql.find(end, 0, "group") >= 0 || sql.find(end, 0, "having") >= 0;
        List<Column> columns = new ArrayList<>();
        boolean fixedWidth = true;
        for (int i = start; i <= end; i++) {
            if (i < end && !(sql.depth(i) == 0 && sql.is(i, ","))) {
                continue;
            }
            if (i == start) {
                // Строковый литерал скрыт лексером. Сохраняем его позицию в результате.
                int left = sql.tokens().get(start - 1).end();
                int right = sql.has(i) ? sql.tokens().get(i).start() : query.length();
                if (right <= left || query.substring(left, right).isBlank()) {
                    return Optional.empty();
                }
            }
            if (sql.is(start, "*") || i > start && sql.is(i - 1, "*") && sql.is(i - 2, ".")) {
                DbSchema.Table table = wildcard(sql, start, i, tables);
                if (table != null && !table.columns().isEmpty()) {
                    for (DbSchema.Column field : table.columns()) {
                        columns.add(new Column(field.name(), field.name(), field.type(), ""));
                    }
                } else {
                    fixedWidth = false;
                }
            } else {
                Column projection = column(sql, start, i, tables, grouped);
                columns.add(combined ? new Column(projection.label(), "", "", "") : projection);
            }
            start = i + 1;
        }
        return Optional.of(new SqlProjection(List.copyOf(columns), fixedWidth));
    }

    private static DbSchema.Table wildcard(SqlTokens sql, int start, int end, Map<String, DbSchema.Table> tables) {
        if (end == start + 1) {
            return tables.get("");
        }
        if (end == start + 3 && sql.identifier(start)) {
            return tables.get(sql.name(start));
        }
        return null;
    }

    private static Map<String, DbSchema.Table> tables(SqlTokens sql, int end, DbSchema schema) {
        if (schema == null || schema.isEmpty() || !sql.is(end, "from") || sql.is(0, "with")) {
            return Map.of();
        }
        Map<String, DbSchema.Table> tables = new HashMap<>();
        Map<String, String> sources = SqlColumns.projectionSources(sql);
        sources.forEach((alias, name) -> schema.find(name)
                .filter(table -> !table.isOpaque() && !table.isAmbiguous())
                .ifPresent(table -> tables.put(alias, table)));
        if (sources.size() == 1 && tables.size() == 1) {
            tables.put("", tables.values().iterator().next());
        } else if (sources.isEmpty()) {
            // Вложенный SELECT в условии WHERE не меняет источник внешней проекции.
            singleTable(sql, end, schema).ifPresent(table -> {
                tables.put("", table);
                int alias = sql.qualifiedNameEnd(end + 1) + 1;
                if (sql.is(alias, "as")) {
                    alias++;
                }
                String name = sql.identifier(alias) && !END.contains(sql.symbol(alias))
                        ? sql.name(alias) : table.name().toLowerCase(Locale.ROOT);
                tables.put(name, table);
            });
        }
        return tables;
    }

    private static Optional<DbSchema.Table> singleTable(SqlTokens sql, int end, DbSchema schema) {
        if (!sql.identifier(end + 1)) {
            return Optional.empty();
        }
        int last = sql.qualifiedNameEnd(end + 1);
        for (int i = last + 1; i < sql.size() && !END.contains(sql.symbol(i)); i++) {
            if (sql.is(i, ",") || sql.is(i, "join") || sql.is(i, "(") || sql.is(i, "apply")) {
                return Optional.empty();
            }
        }
        return schema.find(sql.name(last)).filter(table -> !table.isOpaque() && !table.isAmbiguous());
    }

    private static Column column(
            SqlTokens sql, int start, int end, Map<String, DbSchema.Table> tables, boolean grouped) {
        String label = "";
        if (end - start >= 2 && sql.identifier(end - 1) && sql.is(end - 2, "as")) {
            label = sql.name(end - 1);
            end -= 2;
        } else if (implicitAlias(sql, start, end)) {
            label = sql.name(--end);
        }
        SqlCasts.Cast cast = SqlCasts.outer(sql, start, end).orElse(null);
        if (cast != null) {
            start = cast.start();
            end = cast.end();
        }
        while (start < end && sql.is(start, "(") && sql.close(start) == end - 1) {
            start++;
            end--;
        }
        String aggregate = "";
        if (start + 2 < end && AGGREGATES.contains(sql.symbol(start)) && sql.close(start + 1) == end - 1) {
            aggregate = sql.symbol(start);
            start += 2;
            end--;
            if (sql.is(start, "distinct") || sql.is(start, "all")) {
                start++;
            }
        }
        DbSchema.Table table = null;
        String source = "";
        if (start < end && sql.identifier(start) && sql.qualifiedNameEnd(start) == end - 1) {
            source = sql.name(end - 1);
            table = tables.get(end - start >= 3 ? sql.name(end - 3) : "");
            if (label.isEmpty() && aggregate.isEmpty() && cast == null && !NOT_ALIAS.contains(sql.symbol(start))) {
                label = source;
            }
        }
        String type = source.isEmpty() || table == null ? "" : table.find(source).map(DbSchema.Column::type).orElse("");
        if (cast != null) {
            type = cast.type();
        } else if (aggregate.equals("count")) {
            type = "bigint";
        } else if (aggregate.equals("avg") || aggregate.equals("sum")) {
            type = "";
        }
        String nullable = grouped || aggregate.equals("count") ? "" : aggregate.toUpperCase(Locale.ROOT);
        return new Column(label, source, type, nullable);
    }

    private static boolean implicitAlias(SqlTokens sql, int start, int end) {
        if (end - start < 2 || !sql.identifier(end - 1) || NOT_ALIAS.contains(sql.symbol(end - 1))
                || NOT_ALIAS.contains(sql.symbol(end - 2)) && !sql.is(end - 2, "end")) {
            return false;
        }
        return sql.identifier(end - 2) || sql.is(end - 2, ")") || sql.symbol(end - 2).matches("[0-9]+");
    }

    public boolean completeLabels() {
        return fixedWidth && columns.stream().allMatch(Column::named);
    }

    public List<String> labels() {
        return columns.stream().map(Column::label).toList();
    }

    public Optional<Column> find(String label) {
        return columns.stream().filter(column -> column.named() && column.label().equalsIgnoreCase(label)).findFirst();
    }
}
