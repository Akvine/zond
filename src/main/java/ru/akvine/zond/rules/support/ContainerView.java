package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.text.StringElements;

import java.util.function.Predicate;

/** Отображение индексов вложенных subList, reversed и Arrays.asList на исходный объект. */
public record ContainerView(int start, int step, int size) {
    public static final ContainerView UNKNOWN = new ContainerView(-1, 0, 0);

    public int address(int index) {
        return index >= 0 && index < size ? start + index * step : -1;
    }

    public static ContainerView resolve(Expression value, Predicate<Expression> root, int size, ArgumentFacts facts, int depth) {
        if (depth >= 8) {
            return UNKNOWN;
        }
        if (root.test(value)) {
            return new ContainerView(0, 1, size);
        }
        Expression source = LocalTypes.initialExpression(value);
        Expression parent = ElementHistory.backing(value);
        if (parent == null || !(source instanceof MethodCallExpr call)) {
            return null;
        }
        ContainerView underlying = resolve(parent, root, size, facts, depth + 1);
        if (underlying == null || underlying == UNKNOWN) {
            return underlying;
        }
        return switch (call.getNameAsString()) {
            case "asList" -> underlying;
            case "reversed" -> new ContainerView(underlying.address(underlying.size - 1), -underlying.step, underlying.size);
            case "subList" -> underlying.slice(call, facts);
            default -> UNKNOWN;
        };
    }

    public ContainerView slice(MethodCallExpr call, ArgumentFacts facts) {
        if (call.getArguments().size() != 2) {
            return UNKNOWN;
        }
        int from = StringElements.index(call.getArgument(0), facts);
        int to = StringElements.index(call.getArgument(1), facts);
        if (from < 0 || from > to || to > size) {
            return UNKNOWN;
        }
        return new ContainerView(address(from), step, to - from);
    }
}
