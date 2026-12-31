package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

/** Для groupingBy важен результат внутри каждой группы. Список и разрешение коллизий могут зависеть от порядка. */
public final class UnorderedCollectors {
    private static final String COLLECTORS = "java.util.stream.Collectors";
    private final OrderCallbacks callbacks;

    public UnorderedCollectors(OrderCallbacks callbacks) {
        this.callbacks = callbacks;
    }

    public boolean ignoresOrder(Expression input, int depth) {
        if (depth >= 8 || !(LocalTypes.initialExpression(input) instanceof MethodCallExpr collector)
                || !LibrarySymbols.on(collector, COLLECTORS)) {
            return false;
        }
        int count = collector.getArguments().size();
        return switch (collector.getNameAsString()) {
            case "toSet", "toUnmodifiableSet", "counting" -> count == 0;
            case "toCollection" -> count == 1 && hashSet(collector.getArgument(0));
            case "summingInt", "summingLong", "averagingInt", "averagingLong",
                    "summarizingInt", "summarizingLong" -> count == 1 && callbacks.safe(collector.getArgument(0));
            case "mapping", "filtering", "flatMapping", "groupingBy", "partitioningBy", "groupingByConcurrent" ->
                    count == 2 && callbacks.safe(collector.getArgument(0))
                            && ignoresOrder(collector.getArgument(1), depth + 1);
            case "toMap", "toConcurrentMap", "toUnmodifiableMap" -> count == 2
                    && callbacks.safe(collector.getArgument(0)) && callbacks.safe(collector.getArgument(1));
            case "teeing" -> count == 3 && ignoresOrder(collector.getArgument(0), depth + 1)
                    && ignoresOrder(collector.getArgument(1), depth + 1) && callbacks.safe(collector.getArgument(2));
            default -> false;
        };
    }

    public static boolean hashSet(Expression supplier) {
        return LocalTypes.initialExpression(supplier) instanceof MethodReferenceExpr factory
                && factory.getIdentifier().equals("new") && factory.getScope().isTypeExpr()
                && LibraryTypes.compatible(factory.getScope().asTypeExpr().getType(), "java.util.HashSet");
    }
}
