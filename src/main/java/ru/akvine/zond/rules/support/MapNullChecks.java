package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.function.Predicate;

/** Результат проверки, когда get вернул null. Неизвестное условие оставляет обе возможности. */
public final class MapNullChecks {
    private MapNullChecks() {
    }

    public static Boolean whenNull(Expression expression, MethodCallExpr get) {
        return whenNull(expression, input -> LocalTypes.initialExpression(input) == get);
    }

    public static Boolean whenNull(Expression expression, Predicate<Expression> isRead) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.EQUALS
                || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            if (Nodes.unwrap(binary.getLeft()).isNullLiteralExpr() && isRead.test(binary.getRight())
                    || Nodes.unwrap(binary.getRight()).isNullLiteralExpr() && isRead.test(binary.getLeft())) {
                return binary.getOperator() == BinaryExpr.Operator.EQUALS;
            }
        }
        if (value instanceof MethodCallExpr call && Evidence.named(call, "isNull", "nonNull")
                && call.getArguments().size() == 1 && LibrarySymbols.on(call, "java.util.Objects")
                && isRead.test(call.getArgument(0))) {
            return call.getNameAsString().equals("isNull");
        }
        return null;
    }
}
