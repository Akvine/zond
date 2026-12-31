package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.LibrarySymbols;

import java.util.List;

/** Только перегрузки, которые упаковывают результат в Optional через Optional.of. */
public final class StreamReductions {
    private static final String OPERATOR = "java.util.function.BinaryOperator";

    private StreamReductions() {
    }

    @FunctionalInterface
    public interface Accumulator {
        public FlowValue combine(LambdaExpr lambda, FlowValue left, FlowValue right);
    }

    public static boolean terminal(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "findAny", "findFirst" -> call.getArguments().isEmpty();
            case "min", "max", "reduce" -> call.getArguments().size() == 1;
            default -> false;
        };
    }

    public static FlowValue selected(Sequence source, MethodCallExpr call, Accumulator accumulator) {
        List<FlowValue> items = source.values();
        if (items.isEmpty() || !terminal(call)) {
            return null;
        }
        String method = call.getNameAsString();
        if (call.getArguments().isEmpty()) {
            return source.selectsNull(method) ? items.getFirst() : null;
        }
        Expression operation = ConstantOperations.stableSource(call.getArgument(0));
        if (missing(operation) || operation instanceof MethodCallExpr factory
                && factory.getArguments().size() == 1
                && (factory.getNameAsString().equals("minBy") || factory.getNameAsString().equals("maxBy"))
                && missing(factory.getArgument(0)) && LibrarySymbols.qualified(factory, OPERATOR)) {
            return null;
        }
        // Для единственного элемента ни сравнение, ни накопитель не вызываются.
        if (items.size() == 1) {
            return items.getFirst();
        }
        if (!method.equals("reduce")) {
            return extreme(items, operation, method.equals("min"));
        }
        if (operation instanceof MethodCallExpr factory && factory.getArguments().size() == 1
                && LibrarySymbols.qualified(factory, OPERATOR)) {
            return switch (factory.getNameAsString()) {
                case "minBy" -> extreme(items, factory.getArgument(0), true);
                case "maxBy" -> extreme(items, factory.getArgument(0), false);
                default -> null;
            };
        }
        if (!(operation instanceof LambdaExpr lambda) || lambda.getParameters().size() != 2
                || source.kind() == Sequence.Kind.UNORDERED_STREAM || source.parallel() && items.size() > 2) {
            return null;
        }
        FlowValue total = items.getFirst();
        for (int i = 1; i < items.size(); i++) {
            total = accumulator.combine(lambda, total, items.get(i));
            if (total == null) {
                return null;
            }
        }
        return total;
    }

    public static boolean missing(Expression expression) {
        Expression current = ConstantOperations.stableSource(expression);
        for (int step = 0; step < 8 && current.isCastExpr(); step++) {
            current = ConstantOperations.stableSource(current.asCastExpr().getExpression());
        }
        return current.isNullLiteralExpr();
    }

    public static FlowValue extreme(List<FlowValue> items, Expression comparator, boolean minimum) {
        StreamNullOrder order = StreamNullOrder.of(comparator);
        if (order == StreamNullOrder.UNKNOWN) {
            return null;
        }
        boolean nullWins = (order == StreamNullOrder.FIRST) == minimum;
        FlowValue selected = null;
        for (FlowValue value : items) {
            if (value.isNull()) {
                selected = value;
            } else if (!nullWins) {
                return null;
            }
        }
        return selected;
    }

    public static boolean concurrentRisk(Sequence source, MethodCallExpr call) {
        return source.parallel() && terminal(call) && call.getArguments().isEmpty()
                && source.values().size() > 1 && source.values().stream().anyMatch(FlowValue::isNull);
    }
}
