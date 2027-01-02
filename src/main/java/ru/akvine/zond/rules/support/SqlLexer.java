package ru.akvine.zond.rules.support;

/**
 * Лексические границы SQL и JPQL. При маскировании сохраняются смещения и строки исходника.
 * В частности, параметр в комментарии и WHERE внутри строки не меняют смысл оператора.
 */
public final class SqlLexer {
    private SqlLexer() {
    }

    public record Result(String text, boolean complete) {
    }

    public static String mask(String sql) {
        return scan(sql, false).text();
    }

    public static String maskLiterals(String sql) {
        return scan(sql, true).text();
    }

    public static boolean complete(String sql) {
        return scan(sql, false).complete();
    }

    /** Проверяет все подстановки. Комментарии и кавычки идентификаторов не образуют строку данных. */
    public static boolean onlyInsideStrings(String sql, String marker) {
        return !marker.isEmpty() && scan(sql, true, marker).complete();
    }

    public static Result scan(String sql, boolean keepIdentifiers) {
        return scan(sql, keepIdentifiers, null);
    }

    private static Result scan(String sql, boolean keepIdentifiers, String marker) {
        int position = marker == null ? -1 : sql.indexOf(marker);
        char[] result = null;
        int offset = 0;
        while (offset < sql.length()) {
            int start = offset;
            char current = sql.charAt(start);
            boolean literal = false;
            boolean identifier = false;
            if (sql.startsWith("--", start)) {
                offset += 2;
                while (offset < sql.length() && !lineBreak(sql.charAt(offset))) {
                    offset++;
                }
            } else if (sql.startsWith("/*", start)) {
                offset = blockEnd(sql, start);
            } else if (current == '[' && (start == 0 || Character.isWhitespace(sql.charAt(start - 1))
                    || "(,.".indexOf(sql.charAt(start - 1)) >= 0)) {
                // SQL Server экранирует имена в том числе с -- и ; квадратными скобками.
                identifier = true;
                offset = quotedEnd(sql, start, ']');
            } else if (current == '\'' || current == '"' || current == '`') {
                literal = current == '\'';
                identifier = !literal;
                offset = quotedEnd(sql, start, current);
            } else if (current == '$' && (start == 0 || !word(sql.charAt(start - 1)))) {
                String delimiter = dollarDelimiter(sql, start);
                if (delimiter == null) {
                    offset++;
                    continue;
                }
                literal = true;
                int close = sql.indexOf(delimiter, start + delimiter.length());
                offset = close < 0 ? -1 : close + delimiter.length();
            } else {
                offset++;
                continue;
            }

            boolean closed = offset >= 0;
            while (position >= 0 && position < offset) {
                if (current != '\'' || position <= start || position + marker.length() >= offset) {
                    return new Result(sql, false);
                }
                position = sql.indexOf(marker, position + marker.length());
            }
            if (!identifier || !keepIdentifiers || !closed) {
                if (result == null) {
                    result = sql.toCharArray();
                }
                int end = closed ? offset : sql.length();
                for (int i = start; i < end; i++) {
                    if (!lineBreak(result[i])) {
                        result[i] = ' ';
                    }
                }
                if (keepIdentifiers && literal && closed) {
                    result[start] = '?';
                }
            }
            if (!closed) {
                return new Result(new String(result), false);
            }
        }
        return new Result(result == null ? sql : new String(result), position < 0);
    }

    public static boolean lineBreak(char c) {
        return c == '\n' || c == '\r';
    }

    public static boolean word(char c) {
        return c == '_' || c == '$' || Character.isLetterOrDigit(c);
    }

    public static String dollarDelimiter(String sql, int start) {
        int i = start + 1;
        if (i < sql.length() && Character.isDigit(sql.charAt(i))) {
            return null;
        }
        while (i < sql.length() && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
            i++;
        }
        return i < sql.length() && sql.charAt(i) == '$' ? sql.substring(start, i + 1) : null;
    }

    public static int blockEnd(String sql, int start) {
        int depth = 1;
        int i = start + 2;
        while (i < sql.length()) {
            if (sql.startsWith("/*", i)) {
                depth++;
                i += 2;
            } else if (sql.startsWith("*/", i)) {
                depth--;
                i += 2;
                if (depth == 0) {
                    return i;
                }
            } else {
                i++;
            }
        }
        return -1;
    }

    public static int quotedEnd(String sql, int start, char quote) {
        for (int i = start + 1; i < sql.length(); i++) {
            char current = sql.charAt(i);
            if (current == quote) {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
                    i++;
                } else {
                    return i + 1;
                }
            } else if (current == '\\' && quote == '\'') {
                i++;
            }
        }
        return -1;
    }
}
