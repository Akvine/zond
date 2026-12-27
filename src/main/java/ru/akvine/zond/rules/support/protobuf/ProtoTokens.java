package ru.akvine.zond.rules.support.protobuf;

import java.util.List;

/** Поток лексем без копирования всего файла. Текст в кавычках не влияет на скобки и комментарии. */
public final class ProtoTokens {
    private static final int MAX_TEXT = 4096;
    private static final int MAX_TOKENS = 1_000_000;
    private final List<String> lines;
    private boolean block;
    private boolean valid = true;
    private int line;
    private int column;
    private int count;

    public record Token(String text, int line, boolean quoted) {
        public boolean is(String value) {
            return !quoted && text.equals(value);
        }

        public boolean identifier() {
            return !quoted && !text.isEmpty() && (Character.isLetter(text.charAt(0)) || text.charAt(0) == '_');
        }
    }

    public ProtoTokens(List<String> lines) {
        this.lines = lines;
    }

    public boolean complete() {
        return valid && !block && line >= lines.size();
    }

    public Token next() {
        if (count >= MAX_TOKENS) {
            valid = false;
            return null;
        }
        while (line < lines.size()) {
            String input = lines.get(line);
            if (column >= input.length()) {
                advance();
                continue;
            }
            if (block) {
                int end = input.indexOf("*/", column);
                if (end < 0) {
                    advance();
                } else {
                    column = end + 2;
                    block = false;
                }
                continue;
            }
            char c = input.charAt(column);
            if (Character.isWhitespace(c) || c == '\uFEFF') {
                column++;
            } else if (input.startsWith("//", column)) {
                advance();
            } else if (input.startsWith("/*", column)) {
                block = true;
                column += 2;
            } else {
                count++;
                return read(input, c);
            }
        }
        return null;
    }

    private void advance() {
        line++;
        column = 0;
    }

    private Token read(String input, char first) {
        int begin = column++;
        boolean quoted = first == '"' || first == '\'';
        if (quoted) {
            while (column < input.length()) {
                char c = input.charAt(column++);
                if (c == first) {
                    return new Token(slice(input, begin + 1, column - 1), line + 1, true);
                }
                if (c == '\\' && column < input.length()) {
                    column++;
                }
            }
            valid = false;
        } else if (part(first)) {
            while (column < input.length() && part(input.charAt(column))) {
                column++;
            }
        }
        return new Token(slice(input, begin, column), line + 1, quoted);
    }

    private String slice(String input, int begin, int end) {
        if (end - begin > MAX_TEXT) {
            valid = false;
            return "";
        }
        return input.substring(begin, end);
    }

    private boolean part(char value) {
        return Character.isLetterOrDigit(value) || value == '_';
    }
}
