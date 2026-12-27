package ru.akvine.zond.rules.support.cql;

import ru.akvine.zond.rules.support.cql.CqlTokens.Token;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Поток CQL с разделением операторов вне строк, комментариев и тел функций. */
public final class CqlLexer {
    private static final int MAX_TOKENS = 16_384;
    private static final int MAX_CHARS = 4_194_304;
    private final String text;
    private int index;
    private int line = 1;
    private boolean complete = true;

    private CqlLexer(String text) {
        this.text = text;
    }

    public static List<CqlTokens> read(String text) {
        if (text.isBlank() || text.length() > MAX_CHARS) {
            return List.of();
        }
        return new CqlLexer(text).statements();
    }

    private List<CqlTokens> statements() {
        List<CqlTokens> result = new ArrayList<>();
        List<Token> tokens = new ArrayList<>();
        boolean batch = false;
        boolean overflow = false;
        while (index < text.length()) {
            Token token = next();
            if (token == null) {
                continue;
            }
            if (!token.quoted() && !token.literal() && token.text().equals(";")) {
                if (!tokens.isEmpty() && !overflow) {
                    CqlTokens statement = new CqlTokens(tokens);
                    if (statement.is(0, "begin") && statement.find(1, "batch") >= 0) {
                        batch = true;
                    }
                    if (!batch) {
                        result.add(statement);
                    } else if (statement.is(0, "apply") && statement.is(1, "batch")) {
                        batch = false;
                    }
                }
                tokens = new ArrayList<>();
                overflow = false;
            } else if (tokens.size() < MAX_TOKENS) {
                tokens.add(token);
            } else {
                overflow = true;
            }
        }
        if (!tokens.isEmpty() && complete && !batch && !overflow) {
            result.add(new CqlTokens(tokens));
        }
        return result;
    }

    private Token next() {
        int start = index;
        int firstLine = line;
        char c = text.charAt(index++);
        if (Character.isWhitespace(c)) {
            if (c == '\n') {
                line++;
            }
            return null;
        }
        if (text.startsWith("--", start) || text.startsWith("//", start)) {
            int end = text.indexOf('\n', index + 1);
            index = end < 0 ? text.length() : end;
            return null;
        }
        if (text.startsWith("/*", start)) {
            advanceTo("*/");
            return null;
        }
        if (text.startsWith("$$", start)) {
            advanceTo("$$");
            return new Token("", false, true, firstLine);
        }
        if (c == '\'' || c == '"') {
            return quoted(c, start, firstLine);
        }
        if (Character.isLetterOrDigit(c) || c == '_') {
            while (index < text.length()) {
                char next = text.charAt(index);
                if (!Character.isLetterOrDigit(next) && next != '_') {
                    break;
                }
                index++;
            }
        } else if ((c == '<' || c == '>' || c == '!') && index < text.length() && text.charAt(index) == '=') {
            index++;
        }
        return new Token(text.substring(start, index).toLowerCase(Locale.ROOT), false, false, firstLine);
    }

    private void advanceTo(String delimiter) {
        index++;
        int end = text.indexOf(delimiter, index);
        if (end < 0) {
            complete = false;
        }
        int target = end < 0 ? text.length() : end + delimiter.length();
        while (index < target) {
            if (text.charAt(index++) == '\n') {
                line++;
            }
        }
    }

    private Token quoted(char quote, int start, int firstLine) {
        while (index < text.length()) {
            char next = text.charAt(index++);
            if (next == '\n') {
                line++;
            }
            if (next != quote) {
                continue;
            }
            if (index < text.length() && text.charAt(index) == quote) {
                index++;
                continue;
            }
            // Тексты строковых литералов не нужны ни для сообщений, ни для сверки типов.
            String name = quote == '"' ? text.substring(start + 1, index - 1).replace("\"\"", "\"") : "";
            return new Token(name, quote == '"', quote == '\'', firstLine);
        }
        complete = false;
        return null;
    }
}
