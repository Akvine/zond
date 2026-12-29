package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.FullMatchChecks;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.RegexArguments;

/** Считает совпадения только для доказанного литерала. Произвольные выражения из проекта не компилируем. */
public record SplitDelimiter(String text) {
    private static final String SPECIAL = "\\.[](){}|+*?^$";
    private static final int MAX_PATTERN = 256;
    private static final int MAX_INPUT = 256 * 1024;

    public static SplitDelimiter of(Expression argument) {
        Expression value = LocalTypes.initialExpression(argument);
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("quote")
                && call.getArguments().size() == 1 && LibrarySymbols.on(call, "java.util.regex.Pattern")) {
            return literal(call.getArgument(0));
        }
        return FullMatchChecks.string(value).map(SplitDelimiter::pattern).orElse(null);
    }

    public static SplitDelimiter literal(Expression argument) {
        return FullMatchChecks.string(Nodes.unwrap(argument)).filter(value -> !value.isEmpty() && value.length() <= MAX_PATTERN)
                .map(SplitDelimiter::new).orElse(null);
    }

    public static SplitDelimiter pattern(String pattern) {
        if (pattern.isEmpty() || pattern.length() > MAX_PATTERN) {
            return null;
        }
        Character single = RegexArguments.separator(pattern);
        if (single != null && !Character.isSurrogate(single)) {
            return new SplitDelimiter(String.valueOf(single));
        }
        if (pattern.startsWith("\\Q") && pattern.endsWith("\\E") && pattern.length() > 4
                && pattern.indexOf("\\E") == pattern.length() - 2) {
            return new SplitDelimiter(pattern.substring(2, pattern.length() - 2));
        }
        if (pattern.length() == 3 && pattern.startsWith("[") && pattern.endsWith("]")
                && "\\^[]".indexOf(pattern.charAt(1)) < 0 && !Character.isSurrogate(pattern.charAt(1))) {
            return new SplitDelimiter(pattern.substring(1, 2));
        }
        StringBuilder plain = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char current = pattern.charAt(i);
            if (current == '\\' && i + 1 < pattern.length()) {
                char next = pattern.charAt(++i);
                if (SPECIAL.indexOf(next) < 0) {
                    return null;
                }
                plain.append(next);
            } else if (SPECIAL.indexOf(current) >= 0) {
                return null;
            } else {
                plain.append(current);
            }
        }
        return new SplitDelimiter(plain.toString());
    }

    /** -1 означает, что точный размер не вычислялся. Ноль — корректный результат для одних разделителей. */
    public int count(String input, long limit, boolean includeDelimiters) {
        if (text.isEmpty() || input.length() > MAX_INPUT || text.length() > MAX_PATTERN) {
            return -1;
        }
        int start = 0;
        int matches = 0;
        int fields = 0;
        int retained = 0;
        while (limit <= 0 || matches < limit - 1) {
            int at = input.indexOf(text, start);
            if (at < 0) {
                break;
            }
            matches++;
            fields++;
            if (at > start) {
                retained = fields;
            }
            if (includeDelimiters) {
                fields++;
                retained = fields;
            }
            start = at + text.length();
        }
        if (matches == 0) {
            return 1;
        }
        return limit != 0 || start < input.length() ? fields + 1 : retained;
    }
}
