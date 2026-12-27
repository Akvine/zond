package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.RelationalQueries.Kind;
import ru.akvine.zond.rules.support.sql.SelectTables.Column;
import ru.akvine.zond.rules.support.sql.SelectTables.Source;

import java.util.List;
import java.util.Set;

/** Цикл возможен, когда повторный шаг без ограничений снова идёт по связи к той же таблице. */
public final class RecursiveSelect {
    private static final Set<String> GUARDS = Set.of("cycle", "limit", "fetch", "any", "all", "exists",
            "array_position", "array_positions", "not", "position", "strpos", "is_cycle", "between");

    private RecursiveSelect() {
    }

    public static void inspect(SelectDocument query) {
        SqlTokens sql = query.sql();
        for (int i = 2; i < sql.size(); i++) {
            if (sql.depth(i) != 0 || !sql.is(i, "as") || !sql.is(i + 1, "(")) {
                continue;
            }
            int columns = sql.is(i - 1, ")") ? query.pair(i - 1) : i;
            String name = sql.name(columns - 1);
            SelectBlock base = query.block(i + 2);
            if (base == null || !sql.is(base.end(), "union") || !sql.is(base.end() + 1, "all")) {
                continue;
            }
            SelectBlock step = query.block(base.end() + 2);
            if (step == null || step.end() != query.pair(i + 1) || guarded(step)) {
                continue;
            }
            if (unbounded(name, columns, base, step)) {
                query.report(Kind.RECURSION, "Шаг рекурсивного запроса «" + name
                        + "» может повторять вершины по циклической связи. Проверьте CYCLE, множество посещённых "
                        + "ключей или ограничение глубины.");
            }
        }
    }

    private static boolean unbounded(String name, int columns, SelectBlock base, SelectBlock step) {
        List<Source> tables = step.tables().sources();
        if (tables.size() != 2 || base.tables().sources().size() != 1) {
            return false;
        }
        Source first = tables.get(0);
        Source second = tables.get(1);
        Source link = first.table() == null ? first : second;
        Source nodes = link == first ? second : first;
        if (nodes.table() == null || nodes.table() != base.tables().sources().get(0).table()) {
            return false;
        }
        SqlTokens sql = step.sql();
        QuerySpan from = step.part("from");
        if (from.find(sql, name) < 0 || second.condition().empty()) {
            return false;
        }
        QuerySpan condition = second.condition().unwrap(step.query());
        int equals = condition.find(sql, "=");
        if (equals < 0) {
            return false;
        }
        Column left = step.tables().column(new QuerySpan(condition.start(), equals));
        Column right = step.tables().column(new QuerySpan(equals + 1, condition.end()));
        if (left == null || right == null || left.source() == right.source()) {
            return false;
        }
        Column recursive = left.source() == link ? left : right;
        Column current = left.source() == nodes ? left : right;
        List<QuerySpan> names = sql.is(columns, "(")
                ? new QuerySpan(columns + 1, step.query().pair(columns)).items(sql) : List.of();
        for (int i = 0; i < Math.min(base.outputs().size(), step.outputs().size()); i++) {
            Column seed = base.tables().column(base.outputs().get(i).value());
            Column next = step.tables().column(step.outputs().get(i).value());
            if (seed == null || next == null || next.source() != nodes || !seed.name().equals(next.name())) {
                continue;
            }
            String alias = i < names.size() ? sql.name(names.get(i).start()) : base.outputs().get(i).alias();
            if ((alias.isEmpty() ? seed.name() : alias).equals(recursive.name())) {
                return references(next, current) || references(current, next);
            }
        }
        return false;
    }

    private static boolean references(Column reference, Column key) {
        return !reference.name().equals(key.name()) && reference.source().table().isForeignKey(reference.name())
                && key.source().table().isUnique(Set.of(key.name()));
    }

    private static boolean guarded(SelectBlock step) {
        SqlTokens sql = step.sql();
        for (int i = step.start(); i < sql.size(); i++) {
            if (GUARDS.contains(sql.symbol(i))) {
                return true;
            }
            if (step.part("where").contains(i) && (sql.is(i, "<") || sql.is(i, "<=")
                    || sql.is(i, ">=") || sql.is(i, "<>") || sql.is(i, "!="))) {
                return true;
            }
        }
        return false;
    }
}
