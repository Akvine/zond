package ru.akvine.zond.rules.support.hibernate;

import java.util.ArrayList;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;
import ru.akvine.zond.rules.support.SqlTokens;

/** SQL маркеры Hibernate. Токены литералов маскируются, исходные позиции нужны для различения '?' и ?. */
public record HibernateSql(String source, SqlTokens tokens) {
    public static HibernateSql parse(String sql) {
        return new HibernateSql(sql, SqlTokens.parse(sql));
    }

    public OptionalInt arity() {
        if (!tokens.singleStatement()) {
            return OptionalInt.empty();
        }
        int count = 0;
        for (int i = 0; i < tokens.size(); i++) {
            if (parameter(i)) {
                if (escapedOperator(i)) {
                    return OptionalInt.empty();
                }
                count++;
            }
        }
        return OptionalInt.of(count);
    }

    public boolean parameter(int index) {
        return tokens.symbol(index).startsWith("?") && original(index) == '?';
    }

    public Set<String> namedParameters() {
        Set<String> names = new LinkedHashSet<>();
        for (int i = 0; i < tokens.size(); i++) {
            String symbol = tokens.symbol(i);
            if (symbol.length() > 1 && symbol.charAt(0) == ':' && !symbol.equals("::")) {
                SqlTokens.Token token = tokens.tokens().get(i);
                names.add(source.substring(token.start() + 1, token.end()));
            }
        }
        return names;
    }

    private boolean escapedOperator(int index) {
        int start = tokens.tokens().get(index).start();
        return start > 0 && "?@\\".indexOf(source.charAt(start - 1)) >= 0
                || start + 1 < source.length() && "?|&".indexOf(source.charAt(start + 1)) >= 0;
    }

    public char original(int index) {
        return tokens.has(index) ? source.charAt(tokens.tokens().get(index).start()) : '\0';
    }

    public List<String> boundColumns() {
        List<String> names = new ArrayList<>();
        int where = tokens.find(0, 0, "where");
        if (where < 0 || tokens.find(where + 1, 0, "or") >= 0) {
            return List.of();
        }
        for (int i = where + 1; i < tokens.size(); i++) {
            if (tokens.is(i, "select") || tokens.is(i, "or") || tokens.is(i, "not")) {
                return List.of();
            }
            if (!parameter(i)) {
                continue;
            }
            if (tokens.is(i - 1, "=") && tokens.identifier(i - 2) && rightBoundary(i + 1)) {
                names.add(tokens.name(i - 2));
            } else if (tokens.is(i + 1, "=") && tokens.identifier(i + 2) && leftBoundary(i - 1)) {
                int end = tokens.qualifiedNameEnd(i + 2);
                if (!rightBoundary(end + 1)) {
                    return List.of();
                }
                names.add(tokens.name(end));
            } else {
                return List.of();
            }
        }
        return names;
    }

    private boolean rightBoundary(int index) {
        return !tokens.has(index) || tokens.is(index, "and") || tokens.is(index, ")") || tokens.is(index, ";");
    }

    private boolean leftBoundary(int index) {
        return tokens.is(index, "where") || tokens.is(index, "and") || tokens.is(index, "(");
    }
}
