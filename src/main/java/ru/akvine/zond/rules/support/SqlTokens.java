package ru.akvine.zond.rules.support;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Токены одного статического запроса. Обе скобки пары имеют глубину внешнего выражения. */
public record SqlTokens(List<Token> tokens) {
    private static final int MAX_LENGTH = 131_072;
    private static final int MAX_DEPTH = 128;
    private static final Pattern TOKEN = Pattern.compile(
            "#\\{[^}]*+}|::|:[\\p{L}_][\\p{L}\\p{N}_$]*|\\?\\d*|<>|!=|<=|>=|==|[\\p{L}\\p{N}_$]+|\\S");
    private static final Set<String> COMMANDS = Set.of("select", "update", "delete", "insert");
    public static final SqlTokens EMPTY = new SqlTokens(List.of());

    public record Token(String value, int depth, boolean quoted, int start, int end) {
        public boolean identifier() {
            return quoted || value.charAt(0) == '_' || Character.isLetter(value.charAt(0));
        }
    }

    public static SqlTokens parse(String sql) {
        if (sql.length() > MAX_LENGTH) {
            return EMPTY;
        }
        SqlLexer.Result masked = SqlLexer.scan(sql, true);
        if (!masked.complete()) {
            return EMPTY;
        }
        String text = masked.text();
        List<Token> tokens = new ArrayList<>();
        Matcher matcher = TOKEN.matcher(text);
        int depth = 0;
        int offset = 0;
        while (matcher.find(offset)) {
            int start = matcher.start();
            char first = text.charAt(start);
            offset = matcher.end();
            boolean quoted = first == '"' || first == '`' || first == '[';
            String value;
            if (quoted) {
                offset = SqlLexer.quotedEnd(text, start, first == '[' ? ']' : first);
                if (offset < 0) {
                    return EMPTY;
                }
                value = text.substring(start + 1, offset - 1);
            } else {
                value = matcher.group();
            }
            if (first == ')' && --depth < 0) {
                return EMPTY;
            }
            tokens.add(new Token(quoted ? value : value.toLowerCase(Locale.ROOT), depth, quoted, start, offset));
            if (first == '(' && ++depth > MAX_DEPTH) {
                return EMPTY;
            }
        }
        if (depth != 0) {
            return EMPTY;
        }
        return new SqlTokens(List.copyOf(tokens));
    }

    public int size() {
        return tokens.size();
    }

    public boolean has(int index) {
        return index >= 0 && index < size();
    }

    public boolean identifier(int index) {
        return has(index) && tokens.get(index).identifier();
    }

    public String name(int index) {
        return has(index) ? tokens.get(index).value().toLowerCase(Locale.ROOT) : "";
    }

    /** Идентификатор "where" никогда не является ключевым словом WHERE. */
    public String symbol(int index) {
        return has(index) && !tokens.get(index).quoted() ? tokens.get(index).value() : "";
    }

    public boolean is(int index, String value) {
        return value.equals(symbol(index));
    }

    public int depth(int index) {
        return has(index) ? tokens.get(index).depth() : -1;
    }

    public int find(int start, int depth, String symbol) {
        for (int i = start; i < size(); i++) {
            if (depth(i) == depth && is(i, symbol)) {
                return i;
            }
        }
        return -1;
    }

    public int close(int open) {
        return is(open, "(") ? find(open + 1, depth(open), ")") : -1;
    }

    public int command() {
        if (!is(0, "with")) {
            return 0;
        }
        for (int i = 1; i < size(); i++) {
            if (depth(i) == 0 && COMMANDS.contains(symbol(i))) {
                return i;
            }
        }
        return -1;
    }

    public boolean singleStatement() {
        int semicolon = find(0, 0, ";");
        return size() > 0 && (semicolon == -1 || semicolon == size() - 1);
    }

    public int qualifiedNameEnd(int start) {
        int last = start;
        while (is(last + 1, ".") && identifier(last + 2)) {
            last += 2;
        }
        return last;
    }

    /** Только константа целиком. В WHERE 1=1 AND id=? ограничение по id остаётся существенным. */
    public boolean constantTrue(int start) {
        int end = size();
        if (is(end - 1, ";")) {
            end--;
        }
        while (is(start, "(") && close(start) == end - 1) {
            start++;
            end--;
        }
        if (end == start + 1) {
            return is(start, "true");
        }
        return end == start + 3 && is(start + 1, "=")
                && (is(start, "1") && is(start + 2, "1") || is(start, "0") && is(start + 2, "0"));
    }

    public boolean unrestrictedChange() {
        int start = command();
        if (!singleStatement() || !(is(start, "update") || is(start, "delete"))) {
            return false;
        }
        // LIMIT, TOP и соединение могут ограничить область изменения без WHERE.
        for (int i = start + 1; i < size(); i++) {
            if (depth(i) == 0) {
                switch (symbol(i)) {
                    case "where" -> {
                        return constantTrue(i + 1);
                    }
                    case "limit", "top", "join", "using" -> {
                        return false;
                    }
                    default -> {
                        // Аргументы и вложенные запросы не задают фильтр внешней команды.
                    }
                }
            }
        }
        return true;
    }
}
