package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Список, из размера которого рассчитана позиция. Произвольный общий числовой предел здесь не подходит. */
public record SelectionIndex(Node source, Expression size) {
    public static SelectionIndex of(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        if (value.isCastExpr()) {
            value = Nodes.unwrap(value.asCastExpr().getExpression());
        }
        if (value instanceof BinaryExpr binary) {
            if (binary.getOperator() == BinaryExpr.Operator.MINUS && IterationBounds.nonNegative(binary.getRight()) == 1) {
                return sizeOf(binary.getLeft());
            }
            if (binary.getOperator() == BinaryExpr.Operator.MULTIPLY) {
                if (random(binary.getLeft())) {
                    return sizeOf(binary.getRight());
                }
                if (random(binary.getRight())) {
                    return sizeOf(binary.getLeft());
                }
            }
        }
        if (!(value instanceof MethodCallExpr call) || !call.getNameAsString().equals("nextInt")
                || call.getScope().filter(SelectionIndex::generator).isEmpty()) {
            return null;
        }
        int count = call.getArguments().size();
        if (count == 1 || count == 2 && IterationBounds.nonNegative(call.getArgument(0)) == 0) {
            return sizeOf(call.getArgument(count - 1));
        }
        return null;
    }

    public static SelectionIndex sizeOf(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        if (!(value instanceof MethodCallExpr size) || !size.getNameAsString().equals("size")
                || !size.getArguments().isEmpty() || size.getScope().isEmpty()) {
            return null;
        }
        Node data = LocalTypes.aliasRoot(size.getScope().orElseThrow()).orElse(null);
        return data == null ? null : new SelectionIndex(data, size);
    }

    public static boolean random(Expression input) {
        return Nodes.unwrap(input) instanceof MethodCallExpr call && call.getNameAsString().equals("random")
                && call.getArguments().isEmpty() && LibrarySymbols.on(call, "java.lang.Math");
    }

    public static boolean generator(Expression input) {
        Expression value = Nodes.unwrap(input);
        if (value instanceof MethodCallExpr factory) {
            return factory.getNameAsString().equals("current")
                    && LibrarySymbols.on(factory, "java.util.concurrent.ThreadLocalRandom")
                    || factory.getNameAsString().equals("getDefault")
                    && LibrarySymbols.on(factory, "java.util.random.RandomGenerator");
        }
        Type type = value.isObjectCreationExpr() ? value.asObjectCreationExpr().getType()
                : LibraryTypes.declared(value).orElse(null);
        if (type == null) {
            return false;
        }
        String owner = switch (LocalTypes.typeName(type)) {
            case "Random", "SplittableRandom" -> "java.util.";
            case "SecureRandom" -> "java.security.";
            case "ThreadLocalRandom" -> "java.util.concurrent.";
            case "RandomGenerator" -> "java.util.random.";
            default -> "";
        };
        return !owner.isEmpty() && LibraryTypes.compatible(type, owner + LocalTypes.typeName(type));
    }
}
