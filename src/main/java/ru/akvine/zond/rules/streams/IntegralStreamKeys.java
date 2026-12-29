package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Для range достаточно сравнить границы. Не создаёт коллекций размером с диапазон. */
public final class IntegralStreamKeys {
    private static final long EXACT_DOUBLE = 1L << 53;
    private static final Set<String> PRESERVING = Set.of("filter", "sorted", "limit", "skip", "takeWhile",
            "dropWhile", "parallel", "sequential", "onClose", "unordered", "distinct", "asLongStream");

    private IntegralStreamKeys() {
    }

    public static boolean proves(MethodCallExpr collector) {
        if (!(collector.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("collect") || call.getArguments().size() != 1
                || call.getArgument(0) != collector || call.getScope().isEmpty()
                || ConstantStreamKeys.projection(Nodes.unwrap(collector.getArgument(0))) == null) {
            return false;
        }
        Expression current = call.getScope().orElseThrow();
        String key = ConstantStreamKeys.projection(Nodes.unwrap(collector.getArgument(0)));
        long limit = bound(key);
        for (int step = 0; step < 18; step++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr method)) {
                return false;
            }
            String name = method.getNameAsString();
            if ((name.equals("range") || name.equals("rangeClosed")) && method.getArguments().size() == 2) {
                boolean ints = LibrarySymbols.on(method, "java.util.stream.IntStream");
                if (!ints && !LibrarySymbols.on(method, "java.util.stream.LongStream")) {
                    return false;
                }
                return limit == Long.MAX_VALUE || ints && limit >= Integer.MAX_VALUE || exact(method, limit);
            }
            if (name.equals("asDoubleStream")) {
                limit = Math.min(limit, EXACT_DOUBLE);
            } else if ((name.equals("map") || name.equals("mapToObj")) && method.getArguments().size() == 1) {
                Expression mapper = Nodes.unwrap(method.getArgument(0));
                String projection = ConstantStreamKeys.projection(mapper);
                if (projection == null) {
                    return false;
                }
                limit = Math.min(limit, bound(projection));
            } else if (!name.equals("boxed") && !PRESERVING.contains(name)) {
                return false;
            }
            if (method.getScope().isEmpty()) {
                return false;
            }
            current = method.getScope().orElseThrow();
        }
        return false;
    }

    public static long bound(String conversion) {
        return switch (conversion) {
            case "float" -> 1L << 24;
            case "double" -> EXACT_DOUBLE;
            default -> Long.MAX_VALUE;
        };
    }

    public static boolean exact(MethodCallExpr range, long max) {
        Long start = ConstantOperations.number(range.getArgument(0));
        Long end = ConstantOperations.number(range.getArgument(1));
        long limit = range.getNameAsString().equals("range") ? max + 1 : max;
        return start != null && end != null && start >= -max && end <= limit;
    }
}
