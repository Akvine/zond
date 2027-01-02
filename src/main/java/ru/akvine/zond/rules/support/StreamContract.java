package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Optional;
import java.util.Set;

public final class StreamContract {
    private static final Set<String> STREAM_TYPES = Set.of("java.util.stream.Stream");
    private static final Set<String> COLLECTIONS = Set.of(
            "Collection", "List", "Set", "ArrayList", "LinkedList", "HashSet", "LinkedHashSet", "TreeSet", "Deque", "Queue");
    private static final Set<String> STAGES = Set.of(
            "map", "filter", "peek", "flatMap", "mapMulti", "sorted", "distinct", "skip", "limit",
            "takeWhile", "dropWhile", "parallel", "sequential", "unordered", "onClose");

    private StreamContract() {
    }

    /** Не переносим гарантию JDK на одноимённые методы DSL и сторонние реализации. */
    public static boolean onStream(MethodCallExpr operation) {
        Expression receiver = operation.getScope().orElse(null);
        if (receiver == null) {
            return false;
        }
        Optional<Boolean> known = Types.isKindOf(receiver, STREAM_TYPES);
        if (known.isPresent()) {
            return known.get();
        }
        Expression current = Nodes.unwrap(receiver);
        for (int step = 0; step < 16 && current instanceof MethodCallExpr call; step++) {
            if (call.getScope().isEmpty() || Types.isDeclaredInProject(call)) {
                return false;
            }
            Expression source = Nodes.unwrap(call.getScope().get());
            if (Evidence.named(call, "stream", "parallelStream")) {
                if (!call.getArguments().isEmpty()) {
                    return LibrarySymbols.on(call, "java.util.Arrays");
                }
                String name = LocalTypes.typeOf(source).orElse("");
                return COLLECTIONS.contains(name) && LibraryTypes.compatible(source, name, "java.util." + name);
            }
            if (Evidence.named(call, "of", "empty", "ofNullable", "concat", "generate", "iterate")) {
                return LibrarySymbols.on(call, "java.util.stream.Stream");
            }
            if (!STAGES.contains(call.getNameAsString())) {
                return false;
            }
            current = source;
        }
        return LibraryTypes.isType(current, "java.util.stream.Stream");
    }
}
