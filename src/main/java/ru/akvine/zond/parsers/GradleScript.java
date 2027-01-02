package ru.akvine.zond.parsers;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Разделяет объявления Gradle DSL, не исполняя скрипт. Номер указывает на начало вызова. */
public final class GradleScript {
    private static final Pattern ADD = Pattern.compile("^add\\s*\\(?\\s*['\"](\\w+)['\"]\\s*,\\s*");
    private static final Pattern VARIABLE = Pattern.compile(
            "^(?:ext\\.|val\\s+|def\\s+|set\\(\\s*['\"])?(\\w[\\w.]*)['\"]?\\s*[=,]\\s*['\"]([^'\"$]+)['\"]\\s*\\)?$");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([\\w.]+)}|\\$([\\w.]+)");

    private GradleScript() {
    }

    public record Statement(int line, String text, boolean constraint) {
        public void readVariable(Map<String, String> variables) {
            Matcher variable = VARIABLE.matcher(text);
            if (variable.matches()) {
                variables.putIfAbsent(variable.group(1), variable.group(2));
            }
        }
    }

    /** Заголовки блоков от внешнего к внутреннему для распределения объявлений между подпроектами. */
    public record Scoped(Statement statement, List<String> blocks) {
    }

    public static List<Scoped> scoped(String script) {
        List<Scoped> output = new ArrayList<>();
        Reader reader = new Reader(header -> true, output);
        script.lines().forEachOrdered(reader::accept);
        reader.finish();
        return List.copyOf(output);
    }

    public static List<Statement> read(Iterable<String> lines) {
        return read(lines, header -> true);
    }

    /** Фильтр применяется при входе в блок. Исключается всё его содержимое, включая вложенные блоки. */
    public static List<Statement> read(Iterable<String> lines, Predicate<String> enterBlock) {
        Reader reader = new Reader(enterBlock, null);
        for (String line : lines) {
            reader.accept(line);
        }
        reader.finish();
        return List.copyOf(reader.result);
    }

    public static String declarations(String script) {
        StringBuilder text = new StringBuilder(script.length());
        for (Statement statement : read(script.lines()::iterator)) {
            if (!statement.constraint()) {
                text.append(statement.text()).append('\n');
            }
        }
        return text.toString();
    }

    public static String substitute(String value, Map<String, String> variables) {
        if (value.indexOf('$') < 0) {
            return value;
        }
        Matcher placeholder = PLACEHOLDER.matcher(value);
        StringBuilder result = new StringBuilder();
        while (placeholder.find()) {
            String name = placeholder.group(1) != null ? placeholder.group(1) : placeholder.group(2);
            placeholder.appendReplacement(result, Matcher.quoteReplacement(variables.getOrDefault(name, placeholder.group())));
        }
        placeholder.appendTail(result);
        return result.toString();
    }

    /** Состояние ограничено одним файлом. Скобки и комментарии внутри литерала не меняют глубину блока. */
    public static final class Reader {
        private static final int MAX_SCOPE_DEPTH = 64;
        private final List<Statement> result = new ArrayList<>();
        private final Predicate<String> enterBlock;
        private final List<Scoped> scoped;
        private final Deque<String> headers = new ArrayDeque<>();
        private int skipped;
        private final Deque<Boolean> constraints = new ArrayDeque<>();
        private final StringBuilder statement = new StringBuilder();
        private int line;
        private int start;
        private int depth;
        private boolean comment;
        private String triple;

        private Reader(Predicate<String> enterBlock, List<Scoped> scoped) {
            this.enterBlock = enterBlock;
            this.scoped = scoped;
        }

        private void accept(String source) {
            line++;
            for (int i = 0; i < source.length(); i++) {
                char current = source.charAt(i);
                if (comment) {
                    if (source.startsWith("*/", i)) {
                        comment = false;
                        i++;
                    }
                } else if (triple != null) {
                    if (source.startsWith(triple, i)) {
                        triple = null;
                        i += 2;
                    }
                } else if (source.startsWith("//", i)) {
                    break;
                } else if (source.startsWith("/*", i)) {
                    comment = true;
                    space();
                    i++;
                } else if (current == '\'' || current == '"') {
                    i = quoted(source, i, current);
                } else if (current == '{') {
                    String header = statement.toString().strip();
                    boolean managed = managed() || "constraints".equals(header);
                    finish();
                    constraints.push(managed);
                    if (scoped != null) {
                        headers.addLast(header);
                    }
                    if (skipped > 0 || !enterBlock.test(header)) {
                        skipped++;
                    }
                } else if (current == '}' || current == ';') {
                    finish();
                    if (current == '}' && !constraints.isEmpty()) {
                        constraints.pop();
                        if (scoped != null) {
                            headers.removeLast();
                        }
                        if (skipped > 0) {
                            skipped--;
                        }
                    }
                } else if (!statement.isEmpty() || !Character.isWhitespace(current)) {
                    if (current == '(') {
                        depth++;
                    } else if (current == ')' && depth > 0) {
                        depth--;
                    }
                    append(current);
                }
            }
            if (triple == null && depth == 0 && !continues()) {
                finish();
            } else {
                space();
            }
        }

        private int quoted(String source, int index, char quote) {
            if (index + 2 < source.length() && source.charAt(index + 1) == quote && source.charAt(index + 2) == quote) {
                triple = source.substring(index, index + 3);
                append('#');
                return index + 2;
            }
            append(quote);
            for (int i = index + 1; i < source.length(); i++) {
                char value = source.charAt(i);
                append(value);
                if (value == '\\' && i + 1 < source.length()) {
                    append(source.charAt(++i));
                } else if (value == quote) {
                    return i;
                }
            }
            return source.length();
        }

        private boolean managed() {
            return Boolean.TRUE.equals(constraints.peek());
        }

        private boolean continues() {
            for (int i = statement.length() - 1; i >= 0; i--) {
                char value = statement.charAt(i);
                if (!Character.isWhitespace(value)) {
                    return value == ',';
                }
            }
            return false;
        }

        private void append(char value) {
            if (statement.isEmpty()) {
                start = line;
            }
            statement.append(value);
        }

        private void space() {
            if (!statement.isEmpty() && !Character.isWhitespace(statement.charAt(statement.length() - 1))) {
                statement.append(' ');
            }
        }

        private void finish() {
            depth = 0;
            if (statement.isEmpty()) {
                return;
            }
            if (skipped > 0) {
                statement.setLength(0);
                return;
            }
            String text = statement.toString().stripTrailing();
            statement.setLength(0);
            if (text.startsWith("dependencies.")) {
                text = text.substring("dependencies.".length());
            }
            Matcher add = ADD.matcher(text);
            if (add.find()) {
                text = add.group(1) + " " + text.substring(add.end());
            }
            Statement parsed = new Statement(start, text, managed());
            if (scoped == null) {
                result.add(parsed);
            } else if (headers.size() <= MAX_SCOPE_DEPTH) {
                scoped.add(new Scoped(parsed, List.copyOf(headers)));
            }
        }
    }
}
