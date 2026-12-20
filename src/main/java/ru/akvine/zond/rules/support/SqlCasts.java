package ru.akvine.zond.rules.support;

import java.util.Optional;
import java.util.regex.Pattern;

/** Приведение всего выражения в проекции. В price + tax::int приведено только слагаемое. */
public final class SqlCasts {
    private static final Pattern TYPE = Pattern.compile(
            "[a-z][a-z0-9_]*(?:\\s*\\(\\s*\\d+\\s*(?:,\\s*\\d+\\s*)?\\))?"
                    + "(?:\\s+(?:with(?: local)? time zone|without time zone|precision))?");

    public record Cast(int start, int end, String type) {
    }

    private SqlCasts() {
    }

    public static Optional<Cast> outer(SqlTokens sql, int start, int end) {
        if (end - start < 2) {
            return Optional.empty();
        }
        int depth = sql.depth(start);
        if (sql.is(start, "cast") && sql.close(start + 1) == end - 1) {
            int as = sql.find(start + 2, depth + 1, "as");
            if (as >= start + 2 && as < end - 2) {
                return type(sql, as + 1, end - 1).map(name -> new Cast(start + 2, as, name));
            }
            return Optional.empty();
        }
        int operator = start;
        if (sql.is(start, "(")) {
            operator = sql.close(start) + 1;
        } else if (sql.identifier(start)) {
            operator = sql.qualifiedNameEnd(start) + 1;
            if (sql.is(operator, "(")) {
                operator = sql.close(operator) + 1;
            }
        } else if (sql.symbol(start).matches("[0-9]+")) {
            operator++;
        }
        if (operator < start || operator >= end - 1 || !sql.is(operator, "::")) {
            return Optional.empty();
        }
        int valueEnd = operator;
        return type(sql, operator + 1, end).map(name -> new Cast(start, valueEnd, name));
    }

    private static Optional<String> type(SqlTokens sql, int start, int end) {
        if (end <= start || end - start > 10) {
            return Optional.empty();
        }
        StringBuilder text = new StringBuilder();
        for (int i = start; i < end; i++) {
            String symbol = sql.symbol(i);
            if (symbol.isEmpty() || symbol.length() > 48) {
                return Optional.empty();
            }
            if (!text.isEmpty() && !symbol.equals("(") && !symbol.equals(")") && !symbol.equals(",")
                    && !sql.is(i - 1, "(")) {
                text.append(' ');
            }
            text.append(symbol);
        }
        String name = text.toString();
        return TYPE.matcher(name).matches() ? Optional.of(name) : Optional.empty();
    }
}
