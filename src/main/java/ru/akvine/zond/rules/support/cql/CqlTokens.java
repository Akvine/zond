package ru.akvine.zond.rules.support.cql;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Срез одного оператора CQL. Слова без кавычек приведены к нижнему регистру,
 * имена в двойных кавычках сохраняют регистр и не распознаются как ключевые слова. */
public record CqlTokens(List<Token> tokens) {
    private static final Token END = new Token("", false, false, 1);
    public static final CqlTokens EMPTY = new CqlTokens(List.of());

    public record Token(String text, boolean quoted, boolean literal, int line) {
        public boolean identifier() {
            return quoted || !literal && !text.isEmpty() && (Character.isLetter(text.charAt(0)) || text.charAt(0) == '_');
        }
    }

    public int size() {
        return tokens.size();
    }

    public Token get(int index) {
        return index >= 0 && index < size() ? tokens.get(index) : END;
    }

    public String name(int index) {
        Token token = get(index);
        return token.identifier() ? token.text() : "";
    }

    public String symbol(int index) {
        Token token = get(index);
        return token.quoted() || token.literal() ? "" : token.text();
    }

    public boolean is(int index, String word) {
        return symbol(index).equals(word);
    }

    public int line() {
        return get(0).line();
    }

    public CqlTokens range(int from, int to) {
        if (from < 0 || from >= to || from >= size()) {
            return EMPTY;
        }
        return new CqlTokens(tokens.subList(from, Math.min(to, size())));
    }

    public CqlTokens after(int index) {
        return index < 0 ? EMPTY : range(index + 1, size());
    }

    public CqlTokens inside() {
        return range(1, size() - 1);
    }

    public int find(int first, String word) {
        for (int i = first; i >= 0 && i < size(); i++) {
            if (is(i, word)) {
                return i;
            }
            if (opens(i)) {
                i = close(i);
            }
        }
        return -1;
    }

    public int until(int first, Set<String> stops) {
        for (int i = first; i >= 0 && i < size(); i++) {
            if (stops.contains(symbol(i))) {
                return i;
            }
            if (opens(i)) {
                i = close(i);
            }
        }
        return size();
    }

    private boolean opens(int index) {
        return switch (symbol(index)) {
            case "(", "[", "{" -> true;
            default -> false;
        };
    }

    public int close(int first) {
        if (!opens(first)) {
            return size();
        }
        int depth = 1;
        for (int i = first + 1; i < size(); i++) {
            switch (symbol(i)) {
                case "(", "[", "{" -> depth++;
                case ")", "]", "}" -> {
                    if (--depth == 0) {
                        return i;
                    }
                }
                default -> {
                }
            }
        }
        return size();
    }

    public List<CqlTokens> split(String separator) {
        return split(separator, false);
    }

    public List<CqlTokens> typeParts() {
        return split(",", true);
    }

    private List<CqlTokens> split(String separator, boolean types) {
        if (size() == 0) {
            return List.of();
        }
        List<CqlTokens> parts = new ArrayList<>();
        int first = 0;
        int depth = 0;
        for (int i = 0; i < size(); i++) {
            if (opens(i)) {
                i = close(i);
            } else if (types && is(i, "<")) {
                depth++;
            } else if (types && is(i, ">")) {
                depth--;
            } else if (depth == 0 && is(i, separator)) {
                parts.add(range(first, i));
                first = i + 1;
            }
        }
        parts.add(range(first, size()));
        return parts;
    }

    public boolean binding() {
        return is(0, "?") || is(0, ":") || is(0, "#");
    }

    public boolean uuid() {
        return size() == 9 && is(1, "-") && is(3, "-") && is(5, "-") && is(7, "-")
                && hexGroup(0, 8) && hexGroup(2, 4) && hexGroup(4, 4) && hexGroup(6, 4) && hexGroup(8, 12);
    }

    private boolean hexGroup(int index, int length) {
        String group = symbol(index);
        if (group.length() != length) {
            return false;
        }
        for (int position = 0; position < length; position++) {
            if (Character.digit(group.charAt(position), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    public Long integer() {
        boolean sign = is(0, "-") || is(0, "+");
        int index = sign ? 1 : 0;
        String digits = symbol(index);
        if (digits.isEmpty() || digits.length() > 19 || !Character.isDigit(digits.charAt(0))) {
            return null;
        }
        try {
            return Long.parseLong(sign ? symbol(0) + digits : digits);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }
}
