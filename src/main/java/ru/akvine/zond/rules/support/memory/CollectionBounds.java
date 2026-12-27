package ru.akvine.zond.rules.support.memory;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Guards;

/** Проверяет ограничение на размер того же контейнера по пути к операции добавления. */
public final class CollectionBounds {
    private CollectionBounds() {
    }

    public static boolean limits(MethodCallExpr append, VariableDeclarator field) {
        return Guards.guardedByBranch(append, (test, truth) -> bounded(test, truth, field));
    }

    private static boolean bounded(Expression test, boolean truth, VariableDeclarator field) {
        if (test instanceof MethodCallExpr call && truth && operation(call, "isEmpty", field)) {
            return true;
        }
        if (!(test instanceof BinaryExpr relation)) {
            return false;
        }
        boolean left = operation(relation.getLeft(), "size", field);
        if (!left && !operation(relation.getRight(), "size", field)) {
            return false;
        }
        return switch (relation.getOperator()) {
            case LESS, LESS_EQUALS -> truth == left;
            case GREATER, GREATER_EQUALS -> truth != left;
            case EQUALS -> truth;
            default -> false;
        };
    }

    private static boolean operation(Expression value, String name, VariableDeclarator field) {
        return value instanceof MethodCallExpr call && call.getArguments().isEmpty() && call.getNameAsString().equals(name)
                && call.getScope().map(ReferenceOrigins::identity).orElse(null) == field;
    }
}
