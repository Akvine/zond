package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Вычисляет только явные значения CORS. Неизвестный список нельзя считать пустым. */
public final class CorsValues {
    public enum Origins {
        UNSET, DEFAULT, EMPTY, LIST, WILDCARD, UNKNOWN;

        public boolean all() {
            return this == DEFAULT || this == WILDCARD;
        }

        public Origins plus(Origins other) {
            if (other == UNSET || other == EMPTY || all()) {
                return this;
            }
            if (other.all() || this == UNSET || this == EMPTY) {
                return other;
            }
            return this == UNKNOWN || other == UNKNOWN ? UNKNOWN : LIST;
        }
    }

    private static final Pattern PROPERTY = Pattern.compile("\\$\\{([^:}]+)(?::([^{}]*))?}");

    private CorsValues() {
    }

    public static Origins origins(List<Expression> values, ResponsePath path) {
        return group(values, path, 0);
    }

    private static Origins group(List<Expression> values, ResponsePath path, int depth) {
        Origins result = Origins.EMPTY;
        for (Expression item : values) {
            Origins next = read(item, path, depth);
            if (next == Origins.UNSET && values.size() == 1) {
                return Origins.UNSET;
            }
            result = result.plus(next);
        }
        return result;
    }

    private static Origins read(Expression input, ResponsePath path, int depth) {
        if (depth >= 8) {
            return Origins.UNKNOWN;
        }
        Expression value = path == null ? LocalTypes.initialExpression(input) : path.initial(input);
        if (value.isNullLiteralExpr()) {
            return Origins.UNSET;
        }
        if (value.isArrayCreationExpr()) {
            return value.asArrayCreationExpr().getInitializer()
                    .map(array -> group(array.getValues(), path, depth + 1)).orElse(Origins.UNKNOWN);
        }
        if (value instanceof MethodCallExpr call && collection(call)) {
            return group(call.getArguments(), path, depth + 1);
        }
        String text = string(value);
        if (text == null) {
            return Origins.UNKNOWN;
        }
        if ("*".equals(text) || "*/".equals(text)) {
            return Origins.WILDCARD;
        }
        if (text.contains(",")) {
            int brackets = 0;
            int start = 0;
            for (int i = 0; i <= text.length(); i++) {
                char next = i < text.length() ? text.charAt(i) : ',';
                if (next == '[') {
                    brackets++;
                } else if (next == ']') {
                    brackets--;
                } else if (next == ',' && brackets == 0) {
                    String part = text.substring(start, i).trim();
                    if (part.equals("*") || part.equals("*/")) {
                        return Origins.WILDCARD;
                    }
                    start = i + 1;
                }
            }
        }
        return Origins.LIST;
    }

    private static boolean collection(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "asList" -> LibrarySymbols.on(call, "java.util.Arrays");
            case "of", "copyOf" -> LibrarySymbols.on(call, "java.util.List");
            case "singletonList", "emptyList" -> LibrarySymbols.on(call, "java.util.Collections");
            default -> false;
        };
    }

    public static Boolean flag(Expression input, ResponsePath path) {
        Expression value = path == null ? LocalTypes.initialExpression(input) : path.initial(input);
        if (LibrarySymbols.constantOwner(value, "java.lang.Boolean")) {
            return switch (LibrarySymbols.constantName(value)) {
                case "TRUE" -> Boolean.TRUE;
                case "FALSE" -> Boolean.FALSE;
                default -> null;
            };
        }
        String text = string(value);
        if ("true".equalsIgnoreCase(text)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(text)) {
            return Boolean.FALSE;
        }
        return null;
    }

    private static String string(Expression value) {
        Object known = ConstantValues.evaluate(value).orElse(null);
        if (!(known instanceof String || known instanceof Boolean)) {
            return null;
        }
        String text = known.toString();
        if (!text.contains("${")) {
            return text;
        }
        Matcher match = PROPERTY.matcher(text);
        if (!match.matches()) {
            return null;
        }
        SpringConditions config = SpringConditions.forNode(value);
        String key = match.group(1);
        return config.hasSetting(key) ? config.setting(key).orElse(null) : match.group(2);
    }
}
