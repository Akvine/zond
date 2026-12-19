package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.Set;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.StreamChains;

/** Оцениваем число прочитанных элементов исходной коллекции, а не размер результата. */
public final class StreamTraversal {
    private static final Set<String> ONE_TO_ONE = Set.of(
            "map", "mapToObj", "mapToInt", "mapToLong", "mapToDouble", "asLongStream",
            "asDoubleStream", "boxed", "peek", "onClose", "unordered", "sequential", "parallel");

    private static final Set<String> SIZED = Set.of(
            "HashSet", "LinkedHashSet", "TreeSet", "ArrayDeque", "PriorityQueue", "CopyOnWriteArraySet");

    private StreamTraversal() {}

    public static boolean isBounded(MethodCallExpr stream) {
        boolean parallel = stream.getNameAsString().equals("parallelStream");
        long skipped = 0;
        for (MethodCallExpr stage : StreamChains.callsAfter(stream)) {
            String name = stage.getNameAsString();
            if (ONE_TO_ONE.contains(name)) {
                if (name.equals("parallel") || name.equals("sequential")) {
                    parallel = name.equals("parallel");
                }
                continue;
            }
            // Для SIZED-источников count в JDK 21 может сразу вернуть размер.
            if (name.equals("count")) {
                return stream.getScope().filter(scope -> LinearSources.isList(scope)
                        || LocalTypes.typeOf(scope).filter(SIZED::contains).isPresent()).isPresent();
            }
            if (parallel) {
                return false;
            }
            if (name.equals("skip") && stage.getArguments().size() == 1) {
                long count = IterationBounds.nonNegative(stage.getArgument(0));
                if (!IterationBounds.isSmallBound(count) || !IterationBounds.isSmallBound(skipped + count)) {
                    return false;
                }
                skipped += count;
                continue;
            }
            if (name.equals("findFirst") || name.equals("findAny")) {
                return true;
            }
            if (name.equals("limit") && stage.getArguments().size() == 1) {
                return IterationBounds.isSmallSource(stage);
            }
            // filter, distinct, sorted или переменный skip до limit могут прочитать весь вход.
            return false;
        }
        return false;
    }
}
