package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.parsers.JsonDocument;
import ru.akvine.zond.parsers.YamlNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Выделяет имена и границы аргументов. Текст строк, регулярных выражений и комментариев не исполняется. */
public final class MongoScriptTokens {
    private static final int MAX_TOKENS = 180_000;
    private static final int MAX_DEPTH = 256;
    private final String source;
    private final List<Token> tokens = new ArrayList<>();
    private final Map<Integer, Integer> ends = new HashMap<>();

    private MongoScriptTokens(String source) {
        this.source = source;
    }

    public record Token(String name, int start, int end, int line) {
    }

    public static MongoScriptTokens parse(List<String> lines) {
        long length = lines.size();
        for (String line : lines) {
            length += line.length();
        }
        MongoScriptTokens result = new MongoScriptTokens(length < 4_194_304 ? String.join("\n", lines) : "");
        result.lex();
        return result;
    }

    public String name(int index) {
        return index >= 0 && index < tokens.size() ? tokens.get(index).name() : "";
    }

    public int count() {
        return tokens.size();
    }

    public int line(int index) {
        return tokens.get(index).line();
    }

    public int end(int index) {
        return ends.getOrDefault(index, index);
    }

    public List<YamlNode> arguments(int open) {
        int close = end(open);
        List<YamlNode> values = new ArrayList<>();
        int first = open + 1;
        for (int i = first; i <= close; i++) {
            if (i == close || name(i).equals(",")) {
                if (values.size() >= 8) {
                    return List.of();
                }
                if (i > first) {
                    int from = tokens.get(first).start();
                    int to = tokens.get(i - 1).end();
                    values.add(to - from > 262_140 ? YamlNode.missing() : argument(source.substring(from, to)));
                }
                first = i + 1;
            } else {
                i = end(i);
            }
        }
        return values;
    }

    private static YamlNode argument(String text) {
        return JsonDocument.mongo("[" + text + "]")
                .filter(value -> value.items().size() == 1)
                .map(value -> value.items().get(0))
                .orElse(YamlNode.missing());
    }

    private void lex() {
        int[] stack = new int[MAX_DEPTH];
        int depth = 0;
        int line = 1;
        int pos = 0;
        while (pos < source.length() && tokens.size() < MAX_TOKENS) {
            int start = pos;
            int firstLine = line;
            char ch = source.charAt(pos++);
            if (Character.isWhitespace(ch)) {
                if (ch == '\n') {
                    line++;
                }
                continue;
            }
            boolean keep = true;
            String name = "";
            if (source.startsWith("//", start)) {
                int next = source.indexOf('\n', pos + 1);
                pos = next < 0 ? source.length() : next;
                keep = false;
            } else if (source.startsWith("/*", start)) {
                int next = source.indexOf("*/", pos + 1);
                pos = next < 0 ? source.length() : next + 2;
                keep = false;
            } else if (ch == '\'' || ch == '"' || ch == '`' || ch == '/') {
                pos = quoted(pos, ch);
            } else if (Character.isJavaIdentifierPart(ch)) {
                while (pos < source.length() && Character.isJavaIdentifierPart(source.charAt(pos))) {
                    pos++;
                }
                name = source.substring(start, pos);
            } else {
                name = Character.toString(ch);
            }
            for (int i = start; i < pos; i++) {
                if (source.charAt(i) == '\n') {
                    line++;
                }
            }
            if (!keep) {
                continue;
            }
            if ("([{".indexOf(ch) >= 0) {
                if (depth >= MAX_DEPTH) {
                    return;
                }
                stack[depth++] = tokens.size();
            } else if (")]}".indexOf(ch) >= 0) {
                if (depth == 0) {
                    return;
                }
                int open = stack[--depth];
                if ("([{".indexOf(name(open)) != ")]}".indexOf(ch)) {
                    return;
                }
                ends.put(open, tokens.size());
            }
            tokens.add(new Token(name, start, pos, firstLine));
        }
    }

    private int quoted(int pos, char delimiter) {
        boolean characterClass = false;
        while (pos < source.length()) {
            char current = source.charAt(pos++);
            if (current == '\\' && pos < source.length()) {
                pos++;
            } else if (delimiter == '/' && current == '\n') {
                return pos;
            } else if (delimiter == '/' && (current == '[' || current == ']')) {
                characterClass = current == '[';
            } else if (!characterClass && current == delimiter) {
                return pos;
            }
        }
        return pos;
    }
}
