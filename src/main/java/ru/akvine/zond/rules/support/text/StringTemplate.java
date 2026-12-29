package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.LibrarySymbols;

import java.util.ArrayList;
import java.util.List;

/** Безопасная подстановка строк без запуска Formatter и пользовательских преобразований. */
public record StringTemplate(List<Part> parts, List<Expression> arguments) {
    private static final int MAX_PARTS = 128;
    private static final int MAX_PATTERN = 16_384;

    public record Part(String literal, int argument) {
        public static Part text(String literal) {
            return new Part(literal, -1);
        }

        public static Part slot(int argument) {
            return new Part("", argument);
        }

        @Override
        public String toString() {
            return "Part[argument=" + argument + "]";
        }
    }

    @Override
    public String toString() {
        return "StringTemplate[parts=" + parts.size() + ", arguments=" + arguments.size() + "]";
    }

    public static StringTemplate of(MethodCallExpr call, ArgumentFacts facts) {
        List<Expression> inputs = call.getArguments();
        if (inputs.size() > MAX_PARTS) {
            return null;
        }
        String method = call.getNameAsString();
        if (method.equals("formatted") && call.getScope().isPresent()) {
            return format(facts.text(call.getScope().get()), inputs);
        }
        if (inputs.isEmpty() || !(method.equals("join") || method.equals("format"))
                || !LibrarySymbols.on(call, "java.lang.String")) {
            return null;
        }
        String pattern = facts.text(inputs.getFirst());
        List<Expression> values = inputs.subList(1, inputs.size());
        return method.equals("join") ? join(pattern, values) : format(pattern, values);
    }

    public static StringTemplate join(String separator, List<Expression> values) {
        if (separator == null || separator.length() > MAX_PATTERN || values.size() > MAX_PARTS) {
            return null;
        }
        List<Part> parts = new ArrayList<>();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0 && !separator.isEmpty()) {
                parts.add(Part.text(separator));
            }
            parts.add(Part.slot(i));
        }
        return new StringTemplate(parts, values);
    }

    /** Поддерживаются %s, %N$s и %%. Спецификаторы ширины, точности и локали остаются неизвестными. */
    public static StringTemplate format(String pattern, List<Expression> values) {
        if (pattern == null || pattern.length() > MAX_PATTERN || values.size() > MAX_PARTS) {
            return null;
        }
        int sequential = 0;
        List<Part> parts = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            if (pattern.charAt(i) != '%') {
                text.append(pattern.charAt(i));
                continue;
            }
            if (++i == pattern.length() || parts.size() >= MAX_PARTS * 2) {
                return null;
            }
            if (pattern.charAt(i) == '%') {
                text.append('%');
                continue;
            }
            int position = 0;
            if (pattern.charAt(i) == '0') {
                return null;
            }
            while (i < pattern.length() && pattern.charAt(i) >= '0' && pattern.charAt(i) <= '9') {
                position = position * 10 + pattern.charAt(i++) - '0';
                if (position > MAX_PARTS) {
                    return null;
                }
            }
            if (position > 0 && (i >= pattern.length() || pattern.charAt(i++) != '$')) {
                return null;
            }
            int index = position > 0 ? position - 1 : sequential++;
            if (i >= pattern.length() || pattern.charAt(i) != 's' || index >= values.size()) {
                return null;
            }
            if (!text.isEmpty()) {
                parts.add(Part.text(text.toString()));
                text.setLength(0);
            }
            parts.add(Part.slot(index));
        }
        if (!text.isEmpty()) {
            parts.add(Part.text(text.toString()));
        }
        return new StringTemplate(parts, values);
    }
}
