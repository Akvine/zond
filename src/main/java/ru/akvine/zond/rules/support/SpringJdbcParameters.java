package ru.akvine.zond.rules.support;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** В Spring JDBC имя параметра может содержать путь к свойству, индекс или явные границы :{...}. */
public final class SpringJdbcParameters {
    private static final String SEPARATORS = "\"':&,;()|=+-*%/\\<>^";

    private SpringJdbcParameters() {
    }

    public static Optional<QueryParameters> parse(String sql, boolean named) {
        SqlLexer.Result masked = SqlLexer.scan(sql, false);
        if (!masked.complete()) {
            return Optional.empty();
        }
        return named ? named(masked.text()) : Optional.of(QueryParameters.fromMasked(masked.text()));
    }

    public static Optional<QueryParameters> named(String masked) {
        List<QueryParameters.Token> tokens = new ArrayList<>();
        int length = masked.length();
        for (int offset = 0; offset < length; offset++) {
            char marker = masked.charAt(offset);
            char next = offset + 1 < length ? masked.charAt(offset + 1) : 0;
            if (marker == '?' && (next == '?' || next == '|' || next == '&')
                    || marker == ':' && next == ':' || marker == '\\' && next == ':') {
                offset++;
                continue;
            }
            if (marker == '?') {
                tokens.add(new QueryParameters.Token("?", offset));
                continue;
            }
            if (marker != ':' && marker != '&') {
                continue;
            }
            boolean delimited = marker == ':' && next == '{';
            int start = offset + (delimited ? 2 : 1);
            int end = delimited ? masked.indexOf('}', start) : endOfName(masked, start);
            if (end < 0) {
                return Optional.empty();
            }
            if (end > start) {
                String name = masked.substring(start, end);
                if (delimited && (name.indexOf(':') >= 0 || name.indexOf('{') >= 0)) {
                    return Optional.empty();
                }
                tokens.add(new QueryParameters.Token(":" + name, offset));
            }
            offset = delimited ? end : end - 1;
        }
        return Optional.of(new QueryParameters(masked, tokens));
    }

    private static int endOfName(String sql, int first) {
        boolean indexed = false;
        int end = first;
        while (end < sql.length()) {
            char current = sql.charAt(end);
            if (Character.isWhitespace(current) || SEPARATORS.indexOf(current) >= 0 || current == ']' && !indexed) {
                break;
            }
            if (current == '[' || current == ']') {
                indexed = current == '[';
            }
            end++;
        }
        return end;
    }
}
