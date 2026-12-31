package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

/** Сложение double и выбор одного из равных по ключу объектов зависят от порядка обхода. */
public final class StreamAggregate {
    private final OrderCallbacks callbacks;
    private final UnorderedCollectors collectors;

    public StreamAggregate(OrderCallbacks callbacks) {
        this.callbacks = callbacks;
        this.collectors = new UnorderedCollectors(callbacks);
    }

    public boolean ignoresOrder(MethodCallExpr sorted, MethodCallExpr terminal, boolean originalElements) {
        int count = terminal.getArguments().size();
        return switch (terminal.getNameAsString()) {
            case "count" -> count == 0;
            case "anyMatch", "allMatch", "noneMatch" -> count == 1 && callbacks.safe(terminal.getArgument(0));
            case "sum", "average", "summaryStatistics" -> count == 0 && integral(terminal);
            case "min", "max" -> count == 0 || count == 1 && originalElements
                    && sameTies(sorted, terminal.getArgument(0));
            case "collect" -> count == 1 && collectors.ignoresOrder(terminal.getArgument(0), 0);
            default -> false;
        };
    }

    public static boolean sameTies(MethodCallExpr sorted, Expression argument) {
        Expression second = LocalTypes.initialExpression(argument);
        if (sorted.getArguments().isEmpty()) {
            return natural(second);
        }
        Expression first = LocalTypes.initialExpression(sorted.getArgument(0));
        return first == second || natural(first) && natural(second)
                || first.isNameExpr() && second.isNameExpr() && LocalTypes.findDeclaration(first)
                .filter(name -> !ConstantValues.isReassigned(name))
                .filter(name -> LocalTypes.findDeclaration(second).orElse(null) == name).isPresent();
    }

    public static boolean natural(Expression expression) {
        return expression instanceof MethodCallExpr method && method.getArguments().isEmpty()
                && (method.getNameAsString().equals("naturalOrder") || method.getNameAsString().equals("reverseOrder"))
                && LibrarySymbols.on(method, "java.util.Comparator");
    }

    public static boolean integral(MethodCallExpr terminal) {
        Expression input = terminal.getScope().orElse(null);
        for (int step = 0; input != null && step < 32; step++) {
            Expression value = LocalTypes.initialExpression(input);
            if (!(value instanceof MethodCallExpr call)) {
                return LibraryTypes.declared(value).filter(type ->
                        LibraryTypes.compatible(type, "java.util.stream.IntStream")
                                || LibraryTypes.compatible(type, "java.util.stream.LongStream")).isPresent();
            }
            switch (call.getNameAsString()) {
                case "mapToInt", "mapToLong", "mapMultiToInt", "mapMultiToLong", "flatMapToInt", "flatMapToLong",
                        "asLongStream", "chars", "codePoints" -> {
                    return true;
                }
                case "mapToDouble", "flatMapToDouble", "asDoubleStream", "mapMultiToDouble", "boxed", "mapToObj" -> {
                    return false;
                }
                case "of", "empty", "range", "rangeClosed", "iterate", "generate", "concat" -> {
                    return LibrarySymbols.on(call, "java.util.stream.IntStream")
                            || LibrarySymbols.on(call, "java.util.stream.LongStream");
                }
                case "stream" -> {
                    return !call.getArguments().isEmpty() && LibrarySymbols.on(call, "java.util.Arrays")
                            && LibraryTypes.declared(call.getArgument(0)).filter(type -> type.isArrayType()
                            && (type.asString().equals("int[]") || type.asString().equals("long[]"))).isPresent();
                }
                default -> input = call.getScope().orElse(null);
            }
        }
        return false;
    }
}
