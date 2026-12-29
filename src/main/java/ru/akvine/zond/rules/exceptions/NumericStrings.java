package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Optional;

/** Вычисляет короткие строки без регулярных выражений и без вызовов пользовательского кода. */
public final class NumericStrings {
    private static final int LIMIT = 512;

    private NumericStrings() {
    }

    public static Optional<String> value(Expression expression) {
        return Optional.ofNullable(value(expression, 6));
    }

    private static String value(Expression expression, int depth) {
        if (depth <= 0) {
            return null;
        }
        Expression input = LocalTypes.initialExpression(expression);
        if (input.isStringLiteralExpr()) {
            return input.asStringLiteralExpr().asString();
        }
        if (input.isNameExpr() || input.isFieldAccessExpr()) {
            Expression stable = ConstantOperations.stable(input);
            return stable == null ? null : value(stable, depth - 1);
        }
        if (!(input instanceof MethodCallExpr call)) {
            return ConstantValues.evaluate(input).filter(String.class::isInstance)
                    .map(String.class::cast).orElse(null);
        }
        if (call.getScope().isEmpty() || !Evidence.named(call, "trim", "strip", "substring", "replace",
                "concat", "stripLeading", "stripTrailing")) {
            return null;
        }
        String base = value(call.getScope().orElseThrow(), depth - 1);
        if (base == null || base.length() > LIMIT) {
            return null;
        }
        int count = call.getArguments().size();
        if (count == 0) {
            return switch (call.getNameAsString()) {
                case "trim" -> base.trim();
                case "strip" -> base.strip();
                case "stripLeading" -> base.stripLeading();
                case "stripTrailing" -> base.stripTrailing();
                default -> null;
            };
        }
        if (Evidence.named(call, "substring") && count <= 2) {
            Long begin = ConstantOperations.number(call.getArgument(0));
            Long end = count == 1 ? Long.valueOf(base.length()) : ConstantOperations.number(call.getArgument(1));
            if (begin != null && end != null && begin >= 0 && end >= begin && end <= base.length()) {
                return base.substring(begin.intValue(), end.intValue());
            }
        }
        if (Evidence.named(call, "concat") && count == 1) {
            String suffix = value(call.getArgument(0), depth - 1);
            return suffix != null && base.length() + suffix.length() <= LIMIT ? base + suffix : null;
        }
        if (Evidence.named(call, "replace") && count == 2) {
            String from = value(call.getArgument(0), depth - 1);
            String to = value(call.getArgument(1), depth - 1);
            if (from != null && to != null && !from.isEmpty() && from.length() <= LIMIT && to.length() <= LIMIT
                    && base.length() * Math.max(1, to.length()) <= LIMIT) {
                return base.replace(from, to);
            }
        }
        return null;
    }

    public static String slice(MethodCallExpr parse) {
        return slice(parse, value(Nodes.unwrap(parse.getArgument(0))).orElse(null));
    }

    public static String slice(MethodCallExpr parse, String text) {
        Long begin = ConstantOperations.number(parse.getArgument(1));
        Long end = ConstantOperations.number(parse.getArgument(2));
        if (text == null || begin == null || end == null || begin < 0 || end < begin || end > text.length()) {
            return null;
        }
        return text.substring(begin.intValue(), end.intValue());
    }
}
