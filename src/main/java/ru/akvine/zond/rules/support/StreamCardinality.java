package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.math.BigInteger;
import java.util.Set;

/** Нижняя граница размера. Наличие элемента после skip нельзя доказывать верхней границей. */
public final class StreamCardinality {
    private static final Set<String> FACTORIES = Set.of("Stream", "IntStream", "LongStream", "DoubleStream");
    private static final Set<String> SOURCES = Set.of("of", "ofNullable", "empty", "range", "rangeClosed",
            "concat", "iterate", "generate");

    private StreamCardinality() {
    }

    public static boolean factory(MethodCallExpr source) {
        if (!SOURCES.contains(source.getNameAsString())) {
            return false;
        }
        for (String type : FACTORIES) {
            if (LibrarySymbols.qualified(source, "java.util.stream." + type)) {
                return true;
            }
        }
        return false;
    }

    public static boolean atLeast(MethodCallExpr source, long needed) {
        String name = source.getNameAsString();
        return switch (name) {
            case "of" -> arguments(source, needed);
            case "ofNullable" -> needed == 1 && source.getArguments().size() == 1
                    && OptionalPresence.notNull(Nodes.unwrap(source.getArgument(0)));
            case "range", "rangeClosed" -> range(source, needed);
            case "iterate" -> source.getArguments().size() == 2;
            case "generate" -> source.getArguments().size() == 1;
            default -> false;
        };
    }

    public static boolean arguments(MethodCallExpr factory, long needed) {
        if (factory.getArguments().size() != 1) {
            return factory.getArguments().size() >= needed;
        }
        Expression item = LocalTypes.initialExpression(factory.getArgument(0));
        if (item.isArrayInitializerExpr()) {
            return item.asArrayInitializerExpr().getValues().size() >= needed;
        }
        if (item.isArrayCreationExpr()) {
            if (item.asArrayCreationExpr().getInitializer().isPresent()) {
                return item.asArrayCreationExpr().getInitializer().get().getValues().size() >= needed;
            }
            return item.asArrayCreationExpr().getLevels().get(0).getDimension()
                    .map(ConstantOperations::number).filter(size -> size >= needed).isPresent();
        }
        return needed == 1 && NonEmptyLists.fixedSizeArguments(factory);
    }

    public static boolean range(MethodCallExpr factory, long needed) {
        if (factory.getArguments().size() != 2) {
            return false;
        }
        Long first = ConstantOperations.number(factory.getArgument(0));
        Long last = ConstantOperations.number(factory.getArgument(1));
        if (first == null || last == null) {
            return false;
        }
        // Разность двух long может не поместиться в long.
        BigInteger length = BigInteger.valueOf(last).subtract(BigInteger.valueOf(first));
        long minimumDistance = factory.getNameAsString().equals("rangeClosed") ? needed - 1 : needed;
        return length.compareTo(BigInteger.valueOf(minimumDistance)) >= 0;
    }

    public static boolean collection(CollectionPresence source, long needed) {
        if (needed == 1) {
            return source.proven();
        }
        Expression list = LocalTypes.initialExpression(source.list());
        if (!(list instanceof MethodCallExpr call) || !CollectionPresence.fixedSource(list)) {
            return false;
        }

        return (call.getNameAsString().equals("of") && LibrarySymbols.qualified(call, "java.util.List")
                || call.getNameAsString().equals("asList") && LibrarySymbols.qualified(call, "java.util.Arrays"))
                && arguments(call, needed);
    }

    public static boolean streamReceiver(MethodCallExpr terminal) {
        Expression scope = terminal.getScope().map(Nodes::unwrap).orElse(null);
        if (scope == null) {
            return false;
        }
        if (LocalTypes.typeOf(scope).filter(FACTORIES::contains).isPresent()) {
            return true;
        }
        int remaining = 32;
        while (scope instanceof MethodCallExpr step && --remaining >= 0) {
            if (factory(step) || step.getNameAsString().equals("stream") || step.getNameAsString().equals("parallelStream")) {
                return true;
            }
            scope = step.getScope().map(Nodes::unwrap).orElse(null);
        }
        return false;
    }
}
