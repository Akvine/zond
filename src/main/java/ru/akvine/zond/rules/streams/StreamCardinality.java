package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.NonEmptyLists;
import ru.akvine.zond.rules.support.text.CharacterValue;

import java.util.HashSet;
import java.util.Set;

/** Верхняя граница размера потока. Непонятный оператор, включая flatMap, прерывает доказательство. */
public final class StreamCardinality {
    private static final String STREAM = "java.util.stream.Stream";
    private static final long UNKNOWN = Long.MAX_VALUE;
    private static final Set<String> TEXT_SOURCES = Set.of("chars", "codePoints", "lines");
    private static final Set<String> COLLECTIONS = Set.of("List", "Set", "Collection", "ArrayList", "LinkedList",
            "SortedSet", "TreeSet", "HashSet", "LinkedHashSet", "Deque", "Queue", "ArrayDeque", "Vector");
    private static final Set<String> STREAM_TYPES = Set.of("Stream", "IntStream", "LongStream", "DoubleStream");
    private static final int LIMIT = 18;
    private static final Set<String> SAME_OR_FEWER = Set.of("filter", "takeWhile", "dropWhile", "peek",
            "parallel", "unordered", "sequential", "sorted", "distinct", "onClose");
    private static final Set<String> ONE_TO_ONE = Set.of("map", "mapToObj", "mapToInt", "mapToLong",
            "mapToDouble", "asLongStream", "asDoubleStream", "boxed");
    private static final Set<String> OPTIONALS = Set.of("Optional", "OptionalInt", "OptionalLong", "OptionalDouble");

    private StreamCardinality() {
    }

    public static boolean unique(MethodCallExpr collector) {
        if (!(collector.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("collect") || call.getArguments().size() != 1
                || call.getArgument(0) != collector || call.getScope().isEmpty()) {
            return false;
        }
        Expression stream = call.getScope().get();
        if (atMostOne(stream)) {
            return true;
        }
        Expression key = Nodes.unwrap(collector.getArgument(0));
        return (StreamKeySource.identity(key) || stringIdentity(key)) && distinctStrings(stream);
    }

    public static boolean atMostOne(Expression stream) {
        return bound(stream, 0) <= 1;
    }

    /** Верхняя граница результата count. Значение -1 отличает посторонний метод с таким же именем. */
    public static long countLimit(MethodCallExpr count) {
        if (!count.getNameAsString().equals("count") || count.getScope().isEmpty() || !count.getArguments().isEmpty()) {
            return -1;
        }
        Expression source = count.getScope().get();
        Expression current = source;
        for (int depth = 0; depth < LIMIT; depth++) {
            Expression root = LocalTypes.initialExpression(current);
            if (!(root instanceof MethodCallExpr call)) {
                break;
            }
            String name = call.getNameAsString();
            if (stringStream(call) || collectionStream(call)
                    || STREAM_TYPES.stream().anyMatch(type -> LibrarySymbols.qualified(call, "java.util.stream." + type))
                    || name.equals("stream") && LibrarySymbols.qualified(call, "java.util.Arrays")) {
                return bound(source, 0);
            }
            if (call.getScope().isEmpty() || !(SAME_OR_FEWER.contains(name) || ONE_TO_ONE.contains(name)
                    || name.equals("skip") || name.equals("limit") || name.startsWith("flatMap") || name.startsWith("mapMulti"))) {
                break;
            }
            current = call.getScope().get();
        }
        return LibraryTypes.matches(current, STREAM_TYPES) || LibraryTypes.matches(source, STREAM_TYPES)
                ? bound(source, 0) : -1;
    }

    private static boolean stringStream(MethodCallExpr call) {
        return TEXT_SOURCES.contains(call.getNameAsString()) && call.getArguments().isEmpty()
                && CharacterValue.readsString(call);
    }

    private static boolean collectionStream(MethodCallExpr call) {
        return (call.getNameAsString().equals("stream") || call.getNameAsString().equals("parallelStream"))
                && call.getArguments().isEmpty() && call.getScope().filter(source ->
                LibraryTypes.matches(source, COLLECTIONS) || LibraryTypes.matches(source, OPTIONALS)).isPresent();
    }

    private static long rangeSize(MethodCallExpr call) {
        Long start = ConstantOperations.number(call.getArgument(0));
        Long end = ConstantOperations.number(call.getArgument(1));
        if (start == null || end == null) {
            return UNKNOWN;
        }
        if (end < start) {
            return 0;
        }
        try {
            long distance = Math.subtractExact(end, start);
            return call.getNameAsString().equals("rangeClosed") ? Math.addExact(distance, 1) : distance;
        } catch (ArithmeticException tooLarge) {
            return UNKNOWN;
        }
    }

    private static long bound(Expression stream, int depth) {
        if (depth >= LIMIT || !(LocalTypes.initialExpression(stream) instanceof MethodCallExpr step)) {
            return UNKNOWN;
        }
        String method = step.getNameAsString();
        if (stringStream(step)) {
            return Integer.MAX_VALUE;
        }
        if ((method.equals("range") || method.equals("rangeClosed")) && step.getArguments().size() == 2
                && (LibrarySymbols.qualified(step, "java.util.stream.IntStream")
                || LibrarySymbols.qualified(step, "java.util.stream.LongStream"))) {
            return rangeSize(step);
        }
        if (method.equals("stream") && LibrarySymbols.qualified(step, "java.util.Arrays")) {
            return Integer.MAX_VALUE;
        }
        if (method.equals("limit") || method.equals("skip")) {
            if (step.getArguments().size() != 1 || step.getScope().isEmpty()) {
                return UNKNOWN;
            }
            long count = ConstantValues.evaluate(step.getArgument(0)).filter(Number.class::isInstance)
                    .map(Number.class::cast).map(Number::longValue).orElse(-1L);
            if (method.equals("limit") && count >= 0 && count <= 1) {
                return count;
            }
            long source = bound(step.getScope().get(), depth + 1);
            if (count < 0) {
                return source;
            }
            if (method.equals("skip")) {
                return source == UNKNOWN ? UNKNOWN : Math.max(0, source - count);
            }
            return Math.min(source, count);
        }
        if (SAME_OR_FEWER.contains(method) || ONE_TO_ONE.contains(method)) {
            return step.getScope().map(source -> bound(source, depth + 1)).orElse(UNKNOWN);
        }
        if (method.equals("of") && LibrarySymbols.qualified(step, STREAM)) {
            return suppliedElements(step);
        }
        if ((method.equals("empty") || method.equals("ofNullable")) && LibrarySymbols.qualified(step, STREAM)) {
            return method.equals("empty") ? 0 : 1;
        }
        if ((method.equals("stream") || method.equals("parallelStream")) && step.getScope().isPresent()
                && step.getArguments().isEmpty()) {
            Expression source = step.getScope().get();
            if (LibraryTypes.matches(source, OPTIONALS) || NonEmptyLists.nonEmptyFactory(source)
                    && singleton(LocalTypes.initialExpression(source))) {
                return 1;
            }
            if (LocalTypes.initialExpression(source) instanceof MethodCallExpr factory) {
                if (factory.getNameAsString().equals("of") && (LibrarySymbols.qualified(factory, "java.util.List")
                        || LibrarySymbols.qualified(factory, "java.util.Set"))) {
                    return suppliedElements(factory);
                }
                if (factory.getNameAsString().equals("nCopies") && factory.getArguments().size() == 2
                        && LibrarySymbols.qualified(factory, "java.util.Collections")) {
                    return ConstantValues.evaluate(factory.getArgument(0)).filter(Number.class::isInstance)
                            .map(Number.class::cast).map(Number::longValue).filter(n -> n >= 0).orElse(UNKNOWN);
                }
            }
            if (collectionStream(step)) {
                return Integer.MAX_VALUE;
            }
        }
        return UNKNOWN;
    }

    private static boolean singleton(Expression value) {
        return value instanceof MethodCallExpr call && (call.getNameAsString().equals("singleton")
                || call.getNameAsString().equals("singletonList"));
    }

    private static long suppliedElements(MethodCallExpr factory) {
        if (factory.getArguments().size() != 1) {
            return factory.getArguments().size();
        }
        Expression argument = Nodes.unwrap(factory.getArgument(0));
        if (argument.isArrayCreationExpr() || argument.isArrayInitializerExpr() || argument.isNullLiteralExpr()) {
            return UNKNOWN;
        }
        if (argument.isLiteralExpr() || argument.isObjectCreationExpr()
                || argument.isCastExpr() && !argument.asCastExpr().getType().isArrayType()) {
            return 1;
        }
        String type = LocalTypes.typeOf(argument).orElse("");
        return type.isBlank() || type.endsWith("[]") ? UNKNOWN : 1;
    }

    private static boolean distinctStrings(Expression input) {
        Expression current = input;
        for (int step = 0; step < LIMIT; step++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr method)) {
                return false;
            }
            if (method.getNameAsString().equals("of") && LibrarySymbols.qualified(method, STREAM)) {
                Set<String> seen = new HashSet<>();
                for (Expression value : method.getArguments()) {
                    if (!value.isStringLiteralExpr() || !seen.add(value.asStringLiteralExpr().asString())) {
                        return false;
                    }
                }
                return true;
            }
            if (!SAME_OR_FEWER.contains(method.getNameAsString()) || method.getScope().isEmpty()) {
                return false;
            }
            current = method.getScope().get();
        }
        return false;
    }

    private static boolean stringIdentity(Expression key) {
        if (!(key instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1
                || !(lambda.getExpressionBody().orElse(null) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("valueOf") || call.getArguments().size() != 1
                || !LibrarySymbols.qualified(call, "java.lang.String")) {
            return false;
        }
        Expression input = Nodes.unwrap(call.getArgument(0));
        return input.isNameExpr() && input.asNameExpr().getNameAsString().equals(lambda.getParameter(0).getNameAsString());
    }
}
