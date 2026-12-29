package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;

import java.util.Set;

/** Свойства источника стандартного Stream до конкретной операции. У фильтра размер теряется. */
public record TraversalSource(boolean sized, boolean parallel) {
    private static final Set<String> LISTS = Set.of("List", "ArrayList", "LinkedList", "Vector", "Stack");
    private static final Set<String> COLLECTIONS = Set.of("Collection", "Set", "HashSet", "TreeSet", "LinkedHashSet",
            "Deque", "Queue", "ArrayDeque", "SortedSet", "NavigableSet", "PriorityQueue");
    private static final Set<String> FACTORIES = Set.of("of", "empty", "ofNullable", "range", "rangeClosed");
    private static final Set<String> CHANGES_SIZE = Set.of("filter", "takeWhile", "dropWhile", "distinct", "flatMap",
            "flatMapToInt", "flatMapToLong", "flatMapToDouble", "mapMulti", "mapMultiToInt", "mapMultiToLong",
            "mapMultiToDouble");
    private static final Set<String> STREAMS = Set.of("Stream", "IntStream", "LongStream", "DoubleStream");

    public static boolean stage(String name) {
        return StreamCountTraversal.preserves(name) || CHANGES_SIZE.contains(name);
    }

    /** Последний вызов parallel/sequential определяет режим всей цепочки. */
    public static TraversalSource before(MethodCallExpr operation, Boolean parallel, int targetJava) {
        Expression receiver = operation.getScope().orElse(null);
        boolean sized = true;
        for (int step = 0; receiver != null && step < 32; step++) {
            Expression source = LocalTypes.initialExpression(receiver);
            if (!(source instanceof MethodCallExpr call)) {
                break;
            }
            String name = call.getNameAsString();
            if (!stage(name)) {
                TraversalSource root = origin(call);
                if (root == null) {
                    break;
                }
                return new TraversalSource(sized && root.sized(), parallel != null ? parallel : root.parallel());
            }
            if (parallel == null && (name.equals("parallel") || name.equals("sequential"))) {
                parallel = name.equals("parallel");
            }
            sized &= keepsSize(name, targetJava);
            receiver = call.getScope().orElse(null);
        }
        return null;
    }

    public static boolean keepsSize(String name, int targetJava) {
        if (targetJava > 0 && targetJava < 17 && (name.equals("skip") || name.equals("limit"))) {
            return false;
        }
        return StreamCountTraversal.preserves(name);
    }

    public static TraversalSource origin(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (name.equals("stream") || name.equals("parallelStream")) {
            if (name.equals("stream") && !call.getArguments().isEmpty()
                    && LibrarySymbols.on(call, "java.util.Arrays")) {
                return new TraversalSource(true, false);
            }
            return call.getArguments().isEmpty() && call.getScope().isPresent()
                    ? collection(call.getScope().get(), name.equals("parallelStream")) : null;
        }
        if (!FACTORIES.contains(name) && !name.equals("iterate") && !name.equals("generate")) {
            return null;
        }
        for (String type : STREAMS) {
            if (LibrarySymbols.on(call, "java.util.stream." + type)) {
                boolean wide = type.equals("LongStream") && name.startsWith("range")
                        && IterationBounds.upperBound(call, 4) < 0;
                return new TraversalSource(FACTORIES.contains(name) && !wide, false);
            }
        }
        return null;
    }

    public static TraversalSource collection(Expression source, boolean parallel) {
        Expression base = LocalTypes.initialExpression(source);
        if (base instanceof MethodCallExpr call) {
            if (LibrarySymbols.on(call, "java.util.List") || LibrarySymbols.on(call, "java.util.Set")
                    || call.getNameAsString().equals("asList") && LibrarySymbols.on(call, "java.util.Arrays")) {
                return new TraversalSource(true, parallel);
            }
        }
        Type type = base.isObjectCreationExpr() ? base.asObjectCreationExpr().getType()
                : LibraryTypes.declared(source).orElse(null);
        if (!(type instanceof ClassOrInterfaceType named)) {
            return null;
        }
        String name = named.getNameAsString();
        if ((LISTS.contains(name) || COLLECTIONS.contains(name)) && LibraryTypes.compatible(type, "java.util." + name)) {
            return new TraversalSource(LISTS.contains(name), parallel);
        }
        return null;
    }
}
