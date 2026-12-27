package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.RelationalQueries.Kind;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Различает обычный агрегат, оконный вызов и скалярный вызов вокруг агрегата. */
public final class SelectFunctions {
    private static final Set<String> AGGREGATES = Set.of("avg", "count", "min", "max", "sum", "array_agg",
            "string_agg", "json_agg", "jsonb_agg", "json_object_agg", "jsonb_object_agg", "xmlagg", "every",
            "bool_and", "bool_or", "bit_and", "bit_or", "bit_xor", "stddev", "stddev_pop", "stddev_samp",
            "var_pop", "var_samp", "variance", "corr", "covar_pop", "covar_samp", "percentile_cont",
            "percentile_disc", "mode", "regr_slope", "regr_intercept", "regr_avgx", "regr_avgy", "regr_count",
            "regr_r2", "regr_sxx", "regr_sxy", "regr_syy", "json_arrayagg", "json_objectagg", "range_agg",
            "range_intersect_agg", "any_value", "jsonb_agg_strict", "json_agg_strict", "json_object_agg_strict",
            "jsonb_object_agg_strict", "json_object_agg_unique", "jsonb_object_agg_unique", "listagg");
    private static final Set<String> SIMPLE_WINDOWS = Set.of("row_number", "rank", "dense_rank",
            "lead", "lag", "first_value", "last_value", "nth_value", "ntile", "percent_rank", "cume_dist");

    public record Call(String name, int at, int close, int end, int over, boolean filtered) {
        public boolean window() {
            return over >= 0;
        }

        public QuerySpan argument() {
            return new QuerySpan(at + 2, close);
        }
    }

    private final SelectBlock block;
    private final SqlTokens sql;
    private final List<Call> calls = new ArrayList<>();
    private final Map<Integer, Call> byStart = new HashMap<>();
    private boolean grouped;

    public SelectFunctions(SelectBlock block) {
        this.block = block;
        sql = block.sql();
    }

    public void inspect() {
        Deque<Call> stack = new ArrayDeque<>();
        for (int i = block.start() + 1; i < block.end(); i++) {
            int after = block.query().skipSubquery(i);
            if (after > i) {
                i = after;
                continue;
            }
            if (!sql.is(i + 1, "(") || sql.is(i - 1, ".")) {
                continue;
            }
            String name = sql.symbol(i);
            if (!AGGREGATES.contains(name) && !SIMPLE_WINDOWS.contains(name)) {
                continue;
            }
            Call call = parse(i);
            if (call == null) {
                continue;
            }
            while (!stack.isEmpty() && stack.peek().end() <= i) {
                stack.pop();
            }
            if (misplaced(call, stack.peek())) {
                continue;
            }
            stack.push(call);
            calls.add(call);
            byStart.put(i, call);
            if (call.name().equals("count") && constantBranches(call.argument())) {
                block.report(Kind.COUNT_CASE, "В каждом исходе CASE задано значение, отличное от NULL. "
                        + "COUNT учитывает и ELSE 0. Для подсчёта совпадений уберите ELSE или используйте FILTER.");
            }
            if (call.name().equals("last_value")) {
                frame(call);
            }
            if (!call.window()) {
                grouped = true;
            }
        }
    }

    private Call parse(int at) {
        int close = block.query().pair(at + 1);
        int next = close + 1;
        if (sql.is(next, "within") && sql.is(next + 1, "group") && sql.is(next + 2, "(")) {
            next = block.query().pair(next + 2) + 1;
        }
        boolean filtered = sql.is(next, "filter") && sql.is(next + 1, "(");
        if (filtered) {
            next = block.query().pair(next + 1) + 1;
        }
        int over = -1;
        String name = sql.symbol(at);
        if (sql.is(next, "over") && (sql.is(next + 1, "(") || sql.identifier(next + 1))) {
            over = next + 1;
            next = sql.is(over, "(") ? block.query().pair(over) + 1 : over + 1;
        } else if (SIMPLE_WINDOWS.contains(name)) {
            return null;
        }
        // В SQLite MIN(a,b) и MAX(a,b) являются скалярными функциями.
        if ((name.equals("min") || name.equals("max"))
                && new QuerySpan(at + 2, close).find(sql, ",") >= 0) {
            return null;
        }
        return new Call(name, at, close, next, over, filtered);
    }

    private boolean misplaced(Call call, Call parent) {
        String location = "";
        if (parent != null && (!parent.window() || call.window())) {
            location = "внутри " + parent.name() + "()";
        } else if (block.part("where").contains(call.at())) {
            location = "в WHERE";
        } else if (block.part("group").contains(call.at())) {
            location = "в GROUP BY";
        } else if (block.part("from").contains(call.at())) {
            location = "в FROM или ON";
        } else if (call.window() && block.part("having").contains(call.at())) {
            location = "в HAVING";
        } else if (block.part("limit").contains(call.at()) || block.part("offset").contains(call.at())) {
            location = "в LIMIT или OFFSET";
        }
        if (location.isEmpty()) {
            return false;
        }
        if (call.window()) {
            block.report(Kind.WINDOW, "Оконная функция " + call.name() + "() " + location
                    + ". Вычислите её во вложенном SELECT до применения условия.");
        } else {
            block.report(Kind.AGGREGATE, "Агрегат " + call.name() + "() " + location
                    + ". Проверьте уровень группировки, HAVING или отдельный подзапрос.");
        }
        return true;
    }

    private boolean constantBranches(QuerySpan argument) {
        QuerySpan value = argument.unwrap(block.query());
        if (!value.starts(sql, "case") || !sql.is(value.end() - 1, "end")) {
            return false;
        }
        boolean then = false;
        boolean otherwise = false;
        int result = -1;
        for (int i = value.start() + 1; i < value.end(); i++) {
            if (sql.is(i, "(")) {
                i = block.query().pair(i);
            } else if (sql.is(i, "case")) {
                return false;
            } else if (sql.is(i, "then") || sql.is(i, "else")) {
                if (result >= 0 && !constant(new QuerySpan(result, i))) {
                    return false;
                }
                then |= sql.is(i, "then");
                otherwise |= sql.is(i, "else");
                result = i + 1;
            } else if (result >= 0 && (sql.is(i, "when") || sql.is(i, "end"))) {
                if (!constant(new QuerySpan(result, i))) {
                    return false;
                }
                result = -1;
            }
        }
        return then && otherwise;
    }

    private boolean constant(QuerySpan span) {
        QuerySpan expression = span.withoutCast(block.query());
        if (expression.size() == 1 && block.query().nonEmptyLiteral(expression.start())) {
            return true;
        }
        int first = expression.start();
        if (sql.is(first, "-") || sql.is(first, "+")) {
            first++;
        }
        if (first + 3 == expression.end() && sql.is(first + 1, ".")) {
            return sql.symbol(first).matches("[0-9]+") && sql.symbol(first + 2).matches("[0-9]+");
        }
        return first + 1 == expression.end() && (sql.is(first, "true") || sql.is(first, "false")
                || sql.symbol(first).matches("[0-9]+"));
    }

    private void frame(Call call) {
        int open = call.over();
        if (sql.identifier(open)) {
            for (QuerySpan definition : block.part("window").items(sql)) {
                int name = definition.start();
                if (sql.name(name).equals(sql.name(open)) && sql.is(name + 1, "as")) {
                    open = name + 2;
                    break;
                }
            }
        }
        if (!sql.is(open, "(")) {
            return;
        }
        QuerySpan spec = new QuerySpan(open + 1, block.query().pair(open));
        int order = spec.find(sql, "order");
        if (order < 0 || !sql.is(order + 1, "by")) {
            return;
        }
        for (int i = order + 2; i < spec.end(); i++) {
            if ((sql.is(i, "rows") || sql.is(i, "range") || sql.is(i, "groups"))
                    && sql.depth(i) == sql.depth(order)
                    && !(sql.is(i + 1, "unbounded") && sql.is(i + 2, "preceding") && i + 3 == spec.end())) {
                return;
            }
        }
        block.report(Kind.LAST_VALUE, "LAST_VALUE может вернуть текущее значение или последнее среди равных "
                + "по ORDER BY. Если нужен конец раздела, задайте рамку до UNBOUNDED FOLLOWING.");
    }

    public Call at(int index) {
        return byStart.get(index);
    }

    public List<Call> calls() {
        return calls;
    }

    public boolean grouped() {
        return grouped;
    }
}
