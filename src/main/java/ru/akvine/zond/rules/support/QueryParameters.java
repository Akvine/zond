package ru.akvine.zond.rules.support;

import java.util.ArrayList;
import java.util.List;

/**
 * Параметры JPQL и SQL в порядке появления. Повтор имени сохраняется, поскольку один параметр
 * может участвовать как в проверке на null, так и в IN. Смещения соответствуют исходному запросу.
 */
public record QueryParameters(String masked, List<Token> tokens) {
    public record Token(String value, int offset) {
    }

    public QueryParameters {
        tokens = List.copyOf(tokens);
    }

    public static QueryParameters parse(String query) {
        return fromMasked(SqlLexer.mask(query));
    }

    public static QueryParameters fromMasked(String text) {
        List<Token> tokens = new ArrayList<>();
        int length = text.length();
        for (int start = 0; start < length; start++) {
            char marker = text.charAt(start);
            if (marker != '?' && marker != ':') {
                continue;
            }
            char previous = start > 0 ? text.charAt(start - 1) : 0;
            char next = start + 1 < length ? text.charAt(start + 1) : 0;
            if (previous == '\\' || next == '#' || next == '$' && start + 2 < length && text.charAt(start + 2) == '{') {
                continue;
            }
            int end = start + 1;
            if (marker == ':') {
                if (previous == ':' || start > 0 && Character.isJavaIdentifierPart(previous)
                        || end == length || !Character.isJavaIdentifierStart(next)) {
                    continue;
                }
                while (end < length && Character.isJavaIdentifierPart(text.charAt(end))) {
                    end++;
                }
            } else {
                // PostgreSQL использует операторы JSON ?|, ?& и @?. В JDBC ?? означает литеральный знак вопроса.
                if (next == '?') {
                    start++;
                    continue;
                }
                if (next == '|' || next == '&' || previous == '@') {
                    continue;
                }
                while (end < length && Character.isDigit(text.charAt(end))) {
                    end++;
                }
            }
            tokens.add(new Token(text.substring(start, end), start));
            start = end - 1;
        }
        return new QueryParameters(text, tokens);
    }
}
