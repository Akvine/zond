package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.RelationalQueries.Kind;
import ru.akvine.zond.rules.support.sql.SelectBlock.Output;
import ru.akvine.zond.rules.support.sql.SelectFunctions.Call;
import ru.akvine.zond.rules.support.sql.SelectTables.Column;
import ru.akvine.zond.rules.support.sql.SelectTables.Source;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** PostgreSQL допускает перестановку ключей DISTINCT ON и функциональную зависимость от PRIMARY KEY. */
public final class PostgresGroups {
    private static final Set<String> SORT_MODIFIERS = Set.of("asc", "desc", "first", "last", "nulls");
    private static final Set<String> RESERVED = Set.of("null", "case", "when", "then", "end", "else", "as",
            "and", "or", "not", "interval", "true", "false", "in", "distinct", "is", "order", "by", "collate");
    private final SelectBlock block;
    private final SelectFunctions functions;
    private final SqlTokens sql;
    private final Map<Source, Set<String>> groups = new HashMap<>();
    private final Set<Source> determined = new HashSet<>();

    public PostgresGroups(SelectBlock block, SelectFunctions functions) {
        this.block = block;
        this.functions = functions;
        sql = block.sql();
    }

    public void inspect() {
        distinctOrder();
        if (!functions.grouped() && block.part("group").empty() && block.part("having").empty()) {
            return;
        }
        List<Source> tables = block.tables().sources();
        if (tables.isEmpty() || tables.stream().anyMatch(source -> source.table() == null)
                || !block.part("window").empty() || !collectGroups()) {
            return;
        }
        for (Source table : tables) {
            Set<String> keys = groups.getOrDefault(table, Set.of());
            if (table.table().groupedByPrimaryKey(keys)) {
                determined.add(table);
            }
        }
        for (Output expression : block.outputs()) {
            if (unbound(expression.value())) {
                return;
            }
        }
        if (unbound(block.part("having"))) {
            return;
        }
        for (QuerySpan order : block.part("order").items(sql)) {
            if (unbound(block.resolveOutput(sortValue(order), false))) {
                return;
            }
        }
    }

    private boolean collectGroups() {
        for (QuerySpan item : block.part("group").items(sql)) {
            QuerySpan expression = block.resolveOutput(item, true);
            Column column = block.tables().column(expression);
            if (column == null || !column.known()) {
                return false;
            }
            groups.computeIfAbsent(column.source(), ignored -> new HashSet<>()).add(column.name());
        }
        return true;
    }

    private boolean unbound(QuerySpan value) {
        if (value.size() == 1 && sql.is(value.start(), "*")
                || value.size() == 3 && sql.is(value.start() + 1, ".") && sql.is(value.start() + 2, "*")) {
            for (Source source : block.tables().sources()) {
                if (value.size() == 3 && !source.alias().equals(sql.name(value.start()))) {
                    continue;
                }
                for (String name : source.table().columns().stream().map(c -> c.name()).toList()) {
                    if (missing(new Column(source, name))) {
                        return true;
                    }
                }
            }
        }
        for (int i = value.start(); i < value.end(); i++) {
            int after = block.query().skipSubquery(i);
            if (after > i) {
                i = after;
                continue;
            }
            Call call = functions.at(i);
            if (call != null && !call.window()) {
                i = call.end() - 1;
                continue;
            }
            if (!sql.identifier(i) || RESERVED.contains(sql.symbol(i)) || sql.is(i - 1, "::")
                    || sql.is(i - 1, "as") || sql.is(i - 1, "collate") || sql.is(i + 1, "(")) {
                continue;
            }
            int last = sql.qualifiedNameEnd(i);
            Column column = block.tables().column(new QuerySpan(i, last + 1));
            if (column != null && column.known() && missing(column)) {
                return true;
            }
            i = last;
        }
        return false;
    }

    private boolean missing(Column column) {
        if (determined.contains(column.source())
                || groups.getOrDefault(column.source(), Set.of()).contains(column.name())) {
            return false;
        }
        block.report(Kind.GROUPING, "PostgreSQL не может выбрать «" + column.qualified()
                + "» внутри группы. Сверьте GROUP BY, первичный ключ и агрегирование значения.");
        return true;
    }

    private void distinctOrder() {
        QuerySpan distinct = block.part("distinct");
        if (distinct.empty() || block.part("order").empty()) {
            return;
        }
        Set<String> pending = new HashSet<>();
        for (QuerySpan item : distinct.items(sql)) {
            String key = key(block.resolveOutput(item, false));
            if (key.isEmpty()) {
                return;
            }
            pending.add(key);
        }
        Set<String> seen = new HashSet<>();
        for (QuerySpan order : block.part("order").items(sql)) {
            String key = key(block.resolveOutput(sortValue(order), false));
            if (key.isEmpty()) {
                return;
            }
            if (seen.add(key) && !pending.remove(key)) {
                block.report(Kind.DISTINCT_ORDER, "ORDER BY содержит постороннее выражение до завершения "
                        + "ключей DISTINCT ON. Перенесите остальные критерии сортировки после ключей.");
                return;
            }
            if (pending.isEmpty()) {
                return;
            }
        }
    }

    private QuerySpan sortValue(QuerySpan term) {
        int end = term.end();
        while (end - term.start() > 1 && SORT_MODIFIERS.contains(sql.symbol(end - 1))
                && !sql.is(end - 2, ".")) {
            end--;
        }
        return new QuerySpan(term.start(), end);
    }

    private String key(QuerySpan expression) {
        QuerySpan value = expression.unwrap(block.query());
        Column column = block.tables().column(value);
        if (column != null) {
            return "column " + column.qualified();
        }
        if (value.empty() || value.find(sql, "using") >= 0 || value.find(sql, "collate") >= 0
                || value.size() == 1 && sql.identifier(value.start()) && block.tables().sources().size() > 1) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        for (int i = value.start(); i < value.end(); i++) {
            if (sql.tokens().get(i).quoted() || sql.is(i, "?")) {
                return "";
            }
            if (sql.identifier(i) && !sql.is(i - 1, "::") && !sql.is(i + 1, "(")) {
                int end = sql.qualifiedNameEnd(i);
                Column argument = block.tables().column(new QuerySpan(i, end + 1));
                if (argument != null && argument.known()) {
                    text.append(argument.qualified()).append(' ');
                    i = end;
                    continue;
                }
            }
            text.append(sql.symbol(i)).append(' ');
        }
        return text.toString();
    }
}
