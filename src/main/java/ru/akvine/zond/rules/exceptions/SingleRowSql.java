package ru.akvine.zond.rules.exceptions;

import ru.akvine.zond.rules.support.SqlTokens;

import java.util.Set;

/** Проверяет форму внешнего запроса. Для агрегата строка с NULL и отсутствие строки различаются. */
public final class SingleRowSql {
    private static final Set<String> AGGREGATES = Set.of(
            "count", "sum", "avg", "max", "min", "count_big", "string_agg", "array_agg", "json_agg", "jsonb_agg",
            "json_arrayagg", "json_objectagg", "json_object_agg", "jsonb_object_agg", "bool_and", "bool_or",
            "every", "group_concat", "listagg", "xmlagg", "stddev", "variance", "bit_and", "bit_or");
    private static final Set<String> RESTRICTING = Set.of(
            "having", "union", "intersect", "except", "minus", "limit", "offset", "fetch", "qualify",
            "top", "window", "over");
    private static final Set<String> SCALARS = Set.of(
            "current_timestamp", "current_date", "current_time", "localtimestamp", "sysdate", "nextval", "now", "exists");

    private SingleRowSql() {
    }

    public static boolean returnsRow(String query) {
        SqlTokens tokens = SqlTokens.parse(query);
        int start = tokens.command();
        if (!tokens.singleStatement() || start < 0) {
            return false;
        }
        if (tokens.is(start, "insert")) {
            return insertingOne(tokens, start);
        }
        if (!tokens.is(start, "select")) {
            return false;
        }
        int from = tokens.find(start + 1, 0, "from");
        for (int i = start + 1; i < tokens.size(); i++) {
            if (tokens.depth(i) == 0 && (RESTRICTING.contains(tokens.symbol(i))
                    || tokens.is(i, "group") && tokens.is(i + 1, "by"))) {
                return false;
            }
        }
        if (from < 0 || tokens.is(from + 1, "dual")
                && (!tokens.has(from + 2) || tokens.is(from + 2, ";"))) {
            if (tokens.find(start + 1, 0, "where") >= 0) {
                return false;
            }
            if (SCALARS.contains(tokens.symbol(start + 1))
                    || tokens.is(start + 1, "next") && tokens.is(start + 2, "value") && tokens.is(start + 3, "for")) {
                return true;
            }
        }
        return aggregateProjection(tokens, start + 1, from < 0 ? tokens.size() : from);
    }

    private static boolean aggregateProjection(SqlTokens tokens, int start, int end) {
        boolean aggregate = false;
        for (int i = start; i < end; i++) {
            if (tokens.is(i, "select") || tokens.is(i, "over")) {
                // Вложенный SELECT и оконная функция не гарантируют строку во внешнем запросе.
                return false;
            }
            if (AGGREGATES.contains(tokens.symbol(i)) && tokens.is(i + 1, "(")
                    && !tokens.is(i - 1, ".")) {
                if ((tokens.is(i, "max") || tokens.is(i, "min"))
                        && hasMultipleArguments(tokens, i + 1)) {
                    return false;
                }
                aggregate = true;
            }
        }
        return aggregate;
    }

    private static boolean hasMultipleArguments(SqlTokens tokens, int open) {
        int close = tokens.close(open);
        int comma = tokens.find(open + 1, tokens.depth(open) + 1, ",");
        return comma >= 0 && comma < close;
    }

    private static boolean insertingOne(SqlTokens tokens, int start) {
        int values = tokens.find(start, 0, "values");
        if (values < 0 || !tokens.is(values + 1, "(")) {
            return false;
        }
        return tokens.is(tokens.close(values + 1) + 1, "returning");
    }
}
