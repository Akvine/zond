package ru.akvine.zond.rules.performance;

import ru.akvine.zond.rules.support.SqlTokens;
import ru.akvine.zond.rules.support.sql.PredicatePaths;
import ru.akvine.zond.rules.support.sql.QuerySpan;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Параметры, способные увеличивать числовую позицию. Параметры LIMIT и ограниченный остаток не двигают окно. */
public final class OffsetExpression {
    private static final int MAX_TOKENS = 96;
    private static final int MAX_DEPTH = 10;
    private static final Set<String> END = Set.of("row", "rows", "fetch", "limit", "for", "union", "intersect",
            "except", "returning", ",", ";");
    private static final Set<String> SUM = Set.of("+", "-");
    private static final Set<String> PRODUCT = Set.of("*", "/", "%");
    private final SqlTokens sql;
    private final List<Integer> inputs = new ArrayList<>();

    public OffsetExpression(SqlTokens sql) {
        this.sql = sql;
    }

    public static List<Integer> inputs(SqlTokens sql, int first, boolean limit) {
        int depth = sql.depth(first);
        int end = first;
        while (sql.has(end) && sql.depth(end) >= depth && end - first < MAX_TOKENS) {
            if (sql.depth(end) == depth && END.contains(sql.symbol(end))) {
                break;
            }
            end++;
        }
        if (end - first >= MAX_TOKENS || limit && !sql.is(end, ",")) {
            return List.of();
        }
        OffsetExpression expression = new OffsetExpression(sql);
        expression.collect(new QuerySpan(first, end), 0);
        return expression.inputs;
    }

    public void collect(QuerySpan operand, int depth) {
        QuerySpan value = PredicatePaths.unwrap(sql, operand);
        if (value.empty() || depth >= MAX_DEPTH) {
            return;
        }
        int start = value.start();
        int last = value.end() - 1;
        if (value.size() == 1) {
            inputs.add(start);
            return;
        }
        int operator = operator(value, SUM);
        if (operator < 0) {
            operator = operator(value, PRODUCT);
        }
        if (operator >= 0) {
            QuerySpan left = new QuerySpan(start, operator);
            QuerySpan right = new QuerySpan(operator + 1, value.end());
            if (sql.is(operator, "%") || sql.is(operator, "*") && (zero(left) || zero(right))) {
                return;
            }
            collect(left, depth + 1);
            if (!sql.is(operator, "/")) {
                collect(right, depth + 1);
            }
            return;
        }
        if (sql.is(last - 1, "::")) {
            collect(new QuerySpan(start, last - 1), depth + 1);
            return;
        }
        if (!sql.is(start + 1, "(") || sql.close(start + 1) != last) {
            return;
        }
        QuerySpan arguments = new QuerySpan(start + 2, last);
        switch (sql.symbol(start)) {
            case "cast" -> {
                int as = arguments.find(sql, "as");
                if (as > arguments.start()) {
                    collect(new QuerySpan(arguments.start(), as), depth + 1);
                }
            }
            case "coalesce", "nvl", "ifnull" -> {
                if (!arguments.empty()) {
                    collect(arguments.items(sql).getFirst(), depth + 1);
                }
            }
            case "greatest", "abs", "floor", "ceil", "ceiling", "round" -> {
                for (QuerySpan argument : arguments.items(sql)) {
                    collect(argument, depth + 1);
                }
            }
            default -> {
                // У неизвестной функции результат не обязательно зависит от величины аргумента.
            }
        }
    }

    public int operator(QuerySpan span, Set<String> operators) {
        int depth = sql.depth(span.start());
        for (int i = span.end() - 1; i > span.start(); i--) {
            if (sql.depth(i) == depth && operators.contains(sql.symbol(i))) {
                return i;
            }
        }
        return -1;
    }

    public boolean zero(QuerySpan span) {
        QuerySpan value = PredicatePaths.unwrap(sql, span);
        return value.size() == 1 && sql.is(value.start(), "0");
    }
}
