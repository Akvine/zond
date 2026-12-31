package ru.akvine.zond.rules.support;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Признаки небольшого результата в одном блоке SELECT. Подзапрос в условии не ограничивает внешний набор. */
public final class SelectionBounds {
    private static final Set<String> AGGREGATES = Set.of("count", "sum", "min", "max", "avg", "array_agg",
            "string_agg", "group_concat", "json_agg", "jsonb_agg", "bool_and", "bool_or");
    private static final Set<String> MULTIPLE = Set.of("union", "intersect", "except", "minus");
    private static final Set<String> EXPANDS = Set.of("join", "apply", "unnest", "generate_series", "json_table",
            "connect", "lateral", "unpivot", "rollup", "cube", "grouping");
    private static final Set<String> AFTER_TABLES = Set.of("where", "order", "group", "limit", "offset", "fetch", "having");
    private static final int MAX_NESTING = 6;

    private SelectionBounds() {
    }

    /** Агрегат без GROUP BY возвращает максимум одну строку, в том числе внутри coalesce.
     * Оконная функция и подзапрос в проекции сохраняют строки внешнего набора. */
    public static boolean scalar(SqlTokens sql, int command, int from) {
        boolean aggregate = false;
        for (int i = command + 1; i < from; i++) {
            if (sql.is(i, "select") || sql.is(i, "over") || sql.is(i, "unnest")) {
                return false;
            }
            if (AGGREGATES.contains(sql.symbol(i)) && sql.is(i + 1, "(") && !sql.is(i - 1, ".")) {
                aggregate = true;
            }
        }
        if (!aggregate) {
            return false;
        }
        for (int i = from + 1; i < sql.size(); i++) {
            if (sql.depth(i) == 0 && (MULTIPLE.contains(sql.symbol(i)) || sql.is(i, "group") && sql.is(i + 1, "by"))) {
                return false;
            }
        }
        return true;
    }

    public static boolean rowNumber(SqlTokens sql, int from) {
        int where = sql.find(from + 1, 0, "where");
        if (where < 0) {
            return false;
        }
        boolean restricted = false;
        for (int i = where + 1; i < sql.size(); i++) {
            if (sql.depth(i) != 0) {
                continue;
            }
            if (sql.is(i, "or") || MULTIPLE.contains(sql.symbol(i))) {
                return false;
            }
            if (sql.is(i, "rownum") && (sql.is(i - 1, "where") || sql.is(i - 1, "and"))) {
                int operator = sql.is(i + 1, "(") && sql.is(i + 2, ")") ? i + 3 : i + 1;
                if ((sql.is(operator, "<") || sql.is(operator, "<=") || sql.is(operator, "="))
                        && QueryWindow.amount(sql, operator + 1)) {
                    restricted = true;
                }
            }
        }
        return restricted;
    }

    /** Единственный ограниченный источник без размножения строк через JOIN, UNION или функцию. */
    public static boolean inherited(SqlTokens sql, int command, int from, int depth) {
        if (depth >= MAX_NESTING) {
            return false;
        }
        int open = -1;
        if (sql.is(from + 1, "(")) {
            open = from + 1;
        } else if (sql.is(0, "with") && !sql.is(from + 2, ".") && sql.identifier(from + 1)) {
            for (int i = 1; i < command; i++) {
                if (sql.depth(i) == 0 && sql.identifier(i) && (i == 1 || sql.is(i - 1, ","))
                        && sql.name(i).equals(sql.name(from + 1)) && sql.is(i + 1, "as") && sql.is(i + 2, "(")) {
                    open = i + 2;
                    break;
                }
            }
        }
        if (open < 0 || !sql.is(open + 1, "select")) {
            return false;
        }
        boolean tables = false;
        for (int i = command; i < sql.size(); i++) {
            String symbol = sql.symbol(i);
            if (EXPANDS.contains(symbol)) {
                return false;
            }
            if (sql.depth(i) != 0) {
                continue;
            }
            if (MULTIPLE.contains(symbol) || tables && symbol.equals(",")) {
                return false;
            }
            if (i == from) {
                tables = true;
            } else if (AFTER_TABLES.contains(symbol)) {
                tables = false;
            }
        }
        int close = sql.close(open);
        if (close <= open) {
            return false;
        }
        List<SqlTokens.Token> inner = new ArrayList<>(close - open - 1);
        for (int i = open + 1; i < close; i++) {
            SqlTokens.Token token = sql.tokens().get(i);
            inner.add(new SqlTokens.Token(token.value(), token.depth() - 1, token.quoted(), token.start(), token.end()));
        }
        return SelectionVolume.sql(new SqlTokens(inner), depth + 1) == QueryWindow.RESTRICTED;
    }
}
