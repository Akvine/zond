package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Вычисляем только константы и однозначные свойства. Динамическое выражение не означает ноль попыток. */
public final class RetryValues {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^:}]+)(?::([^{}]*))?}");
    private static final Pattern INTEGER = Pattern.compile("[+]?[0-9]+");

    private RetryValues() {
    }

    public static String member(AnnotationExpr annotation, String name) {
        Expression expression = Queries.member(annotation, name).orElse(null);
        if (expression == null) {
            return "";
        }
        Object value = ConstantValues.evaluate(expression).orElse(null);
        if (value == null) {
            return null;
        }
        return resolve(annotation, value.toString());
    }

    public static String resolve(Node context, String input) {
        if (input == null) {
            return null;
        }
        String text = input.strip();
        if (text.startsWith("#{") && text.endsWith("}")) {
            text = text.substring(2, text.length() - 1).strip();
        }
        if (!text.contains("${")) {
            return text;
        }
        Matcher match = PLACEHOLDER.matcher(text);
        if (!match.matches()) {
            return null;
        }
        SpringConditions conditions = SpringConditions.forNode(context);
        String key = match.group(1).strip();
        if (conditions.hasSetting(key)) {
            return conditions.setting(key).orElse(null);
        }
        return match.group(2);
    }

    public static String first(AnnotationExpr annotation, String... names) {
        for (String name : names) {
            String value = member(annotation, name);
            if (value == null || !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    public static long count(String text, long defaultValue) {
        if (text == null) {
            return -1;
        }
        if (text.isBlank()) {
            return defaultValue;
        }
        String value = text.strip();
        if (!INTEGER.matcher(value).matches()) {
            return -1;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException overflow) {
            return -1;
        }
    }

    public static long millis(String text, long fallback) {
        if (text == null) {
            return -1;
        }
        return text.isBlank() ? fallback : Evidence.millis(text);
    }
}
