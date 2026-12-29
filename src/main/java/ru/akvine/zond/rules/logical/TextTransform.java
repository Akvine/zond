package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.FullMatchChecks;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.text.TextValues;

import java.util.Set;

/** Сопоставляет повторяющиеся чистые операции над одним значением String. */
public final class TextTransform {
    private static final Set<String> TRIM = Set.of("trim", "strip", "stripLeading", "stripTrailing");
    private static final Set<String> REPLACE = Set.of("replace", "replaceFirst", "replaceAll");
    private static final int MAX_STEPS = 8;
    private static final int MAX_CHARS = 32_768;

    private TextTransform() {
    }

    public static boolean supported(Expression receiver) {
        Expression current = Nodes.unwrap(receiver);
        for (int step = 0; step < MAX_STEPS; step++) {
            if (current.isStringLiteralExpr() || current.isTextBlockLiteralExpr()) {
                return true;
            }
            if (current.isNameExpr()) {
                return LocalTypes.typeOf(current).filter("String"::equals).isPresent()
                        && LibraryTypes.compatible(current, "String", "java.lang.String");
            }
            if (!(current instanceof MethodCallExpr call) || !transformation(call)) {
                break;
            }
            current = Nodes.unwrap(call.getScope().orElseThrow());
        }
        return false;
    }

    public static boolean transformation(MethodCallExpr call) {
        int count = call.getArguments().size();
        String operation = call.getNameAsString();
        return call.getScope().isPresent() && (TRIM.contains(operation) && count == 0
                || REPLACE.contains(operation) && count == 2
                || operation.equals("substring") && (count == 1 || count == 2));
    }

    public static boolean same(Expression left, Expression right) {
        for (int depth = 0; depth < MAX_STEPS; depth++) {
            if (TextValues.same(left, right)) {
                return true;
            }
            Expression a = LocalTypes.initialExpression(left);
            Expression b = LocalTypes.initialExpression(right);
            if (a == b) {
                return true;
            }
            if (!(a instanceof MethodCallExpr first) || !(b instanceof MethodCallExpr second)
                    || !transformation(first) || !transformation(second)
                    || !first.getNameAsString().equals(second.getNameAsString()) || !sameArguments(first, second)) {
                return false;
            }
            left = first.getScope().orElseThrow();
            right = second.getScope().orElseThrow();
        }
        return false;
    }

    public static boolean sameArguments(MethodCallExpr left, MethodCallExpr right) {
        if (left.getArguments().size() != right.getArguments().size()) {
            return false;
        }
        for (int i = 0; i < left.getArguments().size(); i++) {
            Expression first = left.getArgument(i);
            Expression second = right.getArgument(i);
            Object value = ConstantValues.evaluate(first).orElse(null);
            if (value != null && value.equals(ConstantValues.evaluate(second).orElse(null))) {
                continue;
            }
            if (!TextValues.same(first, second) || LocalTypes.typeOf(first)
                    .filter(type -> type.equals("int") || type.equals("String") || type.equals("char")).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    public static String literal(Expression expression, int depth) {
        if (depth <= 0) {
            return null;
        }
        Expression current = LocalTypes.initialExpression(expression);
        if (!(current instanceof MethodCallExpr call) || !transformation(call)) {
            return FullMatchChecks.string(current).filter(text -> text.length() <= MAX_CHARS).orElse(null);
        }
        String text = literal(call.getScope().orElseThrow(), depth - 1);
        if (text == null) {
            return null;
        }
        return switch (call.getNameAsString()) {
            case "strip" -> text.strip();
            case "trim" -> text.trim();
            case "stripLeading" -> text.stripLeading();
            case "stripTrailing" -> text.stripTrailing();
            case "substring" -> slice(text, call);
            default -> replace(text, call);
        };
    }

    public static String slice(String text, MethodCallExpr call) {
        Long start = ConstantOperations.number(call.getArgument(0));
        Long end = call.getArguments().size() == 2 ? ConstantOperations.number(call.getArgument(1))
                : Long.valueOf(text.length());
        return start != null && end != null && start >= 0 && end <= text.length() && start <= end
                ? text.substring(start.intValue(), end.intValue()) : null;
    }

    public static String replace(String text, MethodCallExpr call) {
        String replacement = FullMatchChecks.string(call.getArgument(1)).orElse(null);
        if (replacement == null || (text.length() + 1L) * (1L + replacement.length()) > MAX_CHARS) {
            return null;
        }
        if (call.getNameAsString().equals("replace")) {
            return FullMatchChecks.string(call.getArgument(0)).map(target -> text.replace(target, replacement)).orElse(null);
        }
        // Только буквальное совпадение и подстановка без групп и экранирования.
        SplitDelimiter target = SplitDelimiter.of(call.getArgument(0));
        if (target == null || replacement.indexOf('$') >= 0 || replacement.indexOf('\\') >= 0) {
            return null;
        }
        if (call.getNameAsString().equals("replaceAll")) {
            return text.replace(target.text(), replacement);
        }
        int index = text.indexOf(target.text());
        return index < 0 ? text : text.substring(0, index) + replacement + text.substring(index + target.text().length());
    }
}
