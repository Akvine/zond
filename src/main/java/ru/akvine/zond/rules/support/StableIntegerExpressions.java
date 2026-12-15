package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Сравнивает выражения над локальными числами и строками без повторяемых чтений изменяемого состояния. */
public final class StableIntegerExpressions {
    private static final Set<String> INTEGERS = Set.of("byte", "short", "int", "char", "long");
    private static final int MAX_DEPTH = 12;

    private StableIntegerExpressions() {
    }

    public static boolean equivalent(BinaryExpr comparison) {
        return switch (comparison.getOperator()) {
            case EQUALS, NOT_EQUALS, LESS, LESS_EQUALS, GREATER, GREATER_EQUALS ->
                    sameNumbers(Nodes.unwrap(comparison.getLeft()), Nodes.unwrap(comparison.getRight()));
            default -> false;
        };
    }

    public static boolean sameNumbers(Expression left, Expression right) {
        if (left instanceof BinaryExpr first && right instanceof BinaryExpr second
                && first.getOperator() == BinaryExpr.Operator.PLUS && second.getOperator() == BinaryExpr.Operator.PLUS) {
            Value a = number(first.getLeft(), 0);
            Value b = number(first.getRight(), 0);
            if (a == null || b == null) {
                return false;
            }
            Value c = number(second.getLeft(), 0);
            Value d = number(second.getRight(), 0);
            return a.equals(c) && b.equals(d) || a.equals(d) && b.equals(c);
        }
        if (left.isMethodCallExpr() && right.isMethodCallExpr()) {
            Value a = number(left, 0);
            return a != null && a.equals(number(right, 0));
        }
        return false;
    }

    public static Value number(Expression expression, int depth) {
        Expression value = Nodes.unwrap(expression);
        if (depth > MAX_DEPTH) {
            return null;
        }
        if (value.isIntegerLiteralExpr() || value.isLongLiteralExpr() || value.isCharLiteralExpr()) {
            // Различаем int и long, чтобы не спутать суммы с разной шириной переполнения.
            return ConstantValues.evaluate(value)
                    .map(n -> new Value(value.isLongLiteralExpr() ? "long" : "int", n)).orElse(null);
        }
        if (local(value) && LocalTypes.typeOf(value).filter(INTEGERS::contains).isPresent()) {
            return new Value("local", value.asNameExpr().getNameAsString());
        }
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("length")
                && call.getArguments().isEmpty() && call.getScope().isPresent()) {
            Value text = string(call.getScope().get(), depth + 1);
            return text == null ? null : new Value("length", text);
        }
        return null;
    }

    public static Value string(Expression expression, int depth) {
        Expression value = Nodes.unwrap(expression);
        if (depth > MAX_DEPTH) {
            return null;
        }
        if (local(value) && LibraryTypes.isType(value, "java.lang.String")) {
            return new Value("text", value.asNameExpr().getNameAsString());
        }
        if (!(value instanceof MethodCallExpr call) || !call.getNameAsString().equals("substring")
                || call.getScope().isEmpty() || call.getArguments().isEmpty() || call.getArguments().size() > 2) {
            return null;
        }
        Value receiver = string(call.getScope().get(), depth + 1);
        if (receiver == null) {
            return null;
        }
        List<Value> parts = new ArrayList<>();
        parts.add(receiver);
        for (Expression argument : call.getArguments()) {
            Value index = number(argument, depth + 1);
            if (index == null) {
                return null;
            }
            parts.add(index);
        }
        return new Value("substring", List.copyOf(parts));
    }

    public static boolean local(Expression value) {
        return value.isNameExpr() && (LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter
                || LocalTypes.stableLocal(value).isPresent());
    }

    public record Value(String operation, Object operand) {
    }
}
