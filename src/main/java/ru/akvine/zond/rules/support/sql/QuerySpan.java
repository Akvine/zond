package ru.akvine.zond.rules.support.sql;

import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Полуоткрытый интервал токенов. Границы вложенных выражений остаются внутри родительского интервала. */
public record QuerySpan(int start, int end) {
    private static final Set<String> NULL_PRESERVING_TYPES = Set.of("smallint", "int", "int2", "int4", "int8",
            "bigint", "integer", "text", "varchar", "character", "decimal", "numeric", "real", "boolean",
            "bool", "uuid", "date", "timestamp", "timestamptz", "float4", "float8");
    public static final QuerySpan EMPTY = new QuerySpan(0, 0);

    public int size() {
        return Math.max(0, end - start);
    }

    public boolean empty() {
        return start >= end;
    }

    public boolean contains(int index) {
        return start <= index && index < end;
    }

    public boolean starts(SqlTokens sql, String symbol) {
        return !empty() && sql.is(start, symbol);
    }

    public int find(SqlTokens sql, String symbol) {
        int depth = sql.depth(start);
        for (int i = start; i < end; i++) {
            if (sql.depth(i) == depth && sql.is(i, symbol)) {
                return i;
            }
        }
        return -1;
    }

    public QuerySpan unwrap(SelectDocument query) {
        int first = start;
        int last = end;
        while (first + 1 < last && query.sql().is(first, "(") && query.pair(first) == last - 1) {
            first++;
            last--;
        }
        return new QuerySpan(first, last);
    }

    /** Снимает только встроенные приведения, сохраняющие NULL. Приведение ключа не доказывает уникальности. */
    public QuerySpan withoutCast(SelectDocument query) {
        SqlTokens sql = query.sql();
        QuerySpan value = unwrap(query);
        for (int step = 0; step < 8; step++) {
            int begin = value.start();
            int last = value.end() - 1;
            if (value.size() >= 3 && sql.is(last - 1, "::") && NULL_PRESERVING_TYPES.contains(sql.symbol(last))) {
                value = new QuerySpan(begin, last - 1).unwrap(query);
            } else if (value.size() >= 6 && sql.is(begin, "cast") && sql.is(begin + 1, "(")
                    && query.pair(begin + 1) == last && sql.is(last - 2, "as")
                    && NULL_PRESERVING_TYPES.contains(sql.symbol(last - 1))) {
                value = new QuerySpan(begin + 2, last - 2).unwrap(query);
            } else {
                break;
            }
        }
        return value;
    }

    public List<QuerySpan> items(SqlTokens sql) {
        if (empty()) {
            return List.of();
        }
        List<QuerySpan> items = new ArrayList<>();
        int first = start;
        int depth = sql.depth(start);
        for (int i = start; i < end; i++) {
            if (sql.depth(i) == depth && sql.is(i, ",")) {
                items.add(new QuerySpan(first, i));
                first = i + 1;
            }
        }
        items.add(new QuerySpan(first, end));
        return items;
    }
}
