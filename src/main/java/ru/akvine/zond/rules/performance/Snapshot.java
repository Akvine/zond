package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Полная материализация. Представления keySet, subList или unmodifiableList сами по себе ничего не копируют. */
public record Snapshot(Expression site, Expression source, Kind kind) {
    private static final Set<String> COPY_TYPES = Set.of("ArrayList", "LinkedList", "Vector", "ArrayDeque",
            "HashSet", "LinkedHashSet", "TreeSet", "HashMap", "LinkedHashMap", "TreeMap", "PriorityQueue");
    private static final Set<String> STREAM_STEPS = Set.of("parallel", "sequential", "unordered", "map", "mapToObj",
            "mapToInt", "mapToLong", "mapToDouble", "boxed", "peek", "sorted", "distinct");
    private static final Set<String> COLLECTORS = Set.of("toList", "toSet", "toUnmodifiableSet", "toUnmodifiableList",
            "toCollection", "toMap", "toUnmodifiableMap", "toConcurrentMap", "joining");
    private static final Set<String> STRING_STEPS = Set.of("append", "appendCodePoint", "insert", "reverse");
    private static final Set<String> TEXT_BUFFERS = Set.of("StringBuilder", "StringBuffer");

    public enum Kind {
        TEXT, BYTES, JOINER, COLLECTION, MAP
    }

    public static Snapshot of(ObjectCreationExpr copy) {
        if (copy.getArguments().size() != 1 || copy.getAnonymousClassBody().isPresent()) {
            return null;
        }
        String type = copy.getType().getNameAsString();
        if (type.equals("String") && LibraryTypes.isType(copy.getType(), "java.lang.String")) {
            return text(copy, copy.getArgument(0));
        }
        if (COPY_TYPES.contains(type) && LibraryTypes.isType(copy.getType(), "java.util." + type)) {
            return collection(copy, copy.getArgument(0));
        }
        return null;
    }

    public static Snapshot of(MethodCallExpr call) {
        int count = call.getArguments().size();
        return switch (call.getNameAsString()) {
            case "valueOf" -> count == 1 && JavaApiTypes.staticOwner(call, "java.lang.String")
                    ? stringConversion(call, call.getArgument(0)) : null;
            case "toString" -> toStringCall(call, count);
            case "toByteArray" -> count == 0 ? bytes(call, receiver(call)) : null;
            case "substring", "subSequence" -> substring(call, count);
            case "copyOf" -> count == 1 && (JavaApiTypes.staticOwner(call, "java.util.List")
                    || JavaApiTypes.staticOwner(call, "java.util.Set") || JavaApiTypes.staticOwner(call, "java.util.Map"))
                    ? collection(call, call.getArgument(0)) : null;
            case "toArray", "toList", "collect" -> terminal(call, count);
            default -> null;
        };
    }

    public static Snapshot toStringCall(MethodCallExpr call, int count) {
        if (count == 0) {
            return stringConversion(call, receiver(call));
        }
        if (count <= 2 && JavaApiTypes.staticOwner(call, "java.util.Objects")) {
            return stringConversion(call, call.getArgument(0));
        }
        return count == 1 ? bytes(call, receiver(call)) : null;
    }

    public static Snapshot substring(MethodCallExpr call, int count) {
        if (count < 1 || count > 2 || IterationBounds.nonNegative(call.getArgument(0)) < 0) {
            return null;
        }
        Expression target = receiver(call);
        if (count == 2 && (!(Nodes.unwrap(call.getArgument(1)) instanceof MethodCallExpr end)
                || !end.getNameAsString().equals("length") || !end.getArguments().isEmpty()
                || end.getScope().isEmpty() || target == null || !same(end.getScope().get(), target))) {
            return null;
        }
        return text(call, target);
    }

    public static Snapshot terminal(MethodCallExpr call, int count) {
        String name = call.getNameAsString();
        if (count > 1 || name.equals("toList") && count != 0
                || name.equals("collect") && (count != 1
                || !(call.getArgument(0) instanceof MethodCallExpr collector)
                || !COLLECTORS.contains(collector.getNameAsString())
                || !JavaApiTypes.staticOwner(collector, "java.util.stream.Collectors"))) {
            return null;
        }
        Expression current = receiver(call);
        if (current == null) {
            return null;
        }
        for (int step = 0; step < 16 && current instanceof MethodCallExpr stage; step++) {
            if ((stage.getNameAsString().equals("stream") || stage.getNameAsString().equals("parallelStream"))
                    && stage.getArguments().isEmpty()) {
                return collection(call, receiver(stage));
            }
            if (!STREAM_STEPS.contains(stage.getNameAsString())) {
                break;
            }
            current = receiver(stage);
        }
        return name.equals("toArray") ? collection(call, receiver(call)) : null;
    }

    public static Expression receiver(MethodCallExpr call) {
        return call.getScope().map(Snapshot::root).orElse(null);
    }

    public static Expression root(Expression expression) {
        Expression current = LocalTypes.aliasReference(expression);
        for (int step = 0; step < 12 && current instanceof MethodCallExpr call; step++) {
            if (!(STRING_STEPS.contains(call.getNameAsString()) || call.getNameAsString().equals("add")
                    && call.getScope().filter(scope -> LibraryTypes.isType(scope, "java.util.StringJoiner")).isPresent())
                    || call.getScope().isEmpty()) {
                break;
            }
            current = LocalTypes.aliasReference(call.getScope().get());
        }
        return current;
    }

    public static boolean same(Expression first, Expression second) {
        return LocalTypes.findDeclaration(root(first)).filter(source ->
                LocalTypes.findDeclaration(root(second)).orElse(null) == source).isPresent();
    }

    public static Snapshot stringConversion(Expression site, Expression input) {
        if (input == null) {
            return null;
        }
        Expression source = root(input);
        Snapshot text = text(site, source);
        if (text != null) {
            return text;
        }
        if (LibraryTypes.isType(source, "java.util.StringJoiner")) {
            return new Snapshot(site, source, Kind.JOINER);
        }
        Snapshot bytes = bytes(site, source);
        return bytes != null ? bytes : collection(site, source);
    }

    public static Snapshot text(Expression site, Expression source) {
        if (source == null) {
            return null;
        }
        Expression target = root(source);
        return LibraryTypes.matches(target, TEXT_BUFFERS) ? new Snapshot(site, target, Kind.TEXT) : null;
    }

    public static Snapshot bytes(Expression site, Expression source) {
        return source != null && LibraryTypes.isType(source, "java.io.ByteArrayOutputStream")
                ? new Snapshot(site, source, Kind.BYTES) : null;
    }

    public static Snapshot collection(Expression site, Expression input) {
        if (input == null) {
            return null;
        }
        Expression source = LocalTypes.aliasReference(input);
        if (LinearSources.mapView(source)) {
            return new Snapshot(site, receiver(source.asMethodCallExpr()), Kind.MAP);
        }
        if (LinearSources.isCollection(source)) {
            return new Snapshot(site, source, Kind.COLLECTION);
        }
        return LinearSources.isMap(source) ? new Snapshot(site, source, Kind.MAP) : null;
    }
}
