package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.FactoryInputs;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Конечные источники с известным содержимым. Для ленивых источников массив читается в точке collect. */
public final class ConstantStreamKeys {
    private static final String STREAM = "java.util.stream.Stream";
    private static final String INTS = "java.util.stream.IntStream";
    private static final String LONGS = "java.util.stream.LongStream";
    private static final String DOUBLES = "java.util.stream.DoubleStream";
    private static final Set<String> STREAMS = Set.of(STREAM, INTS, LONGS, DOUBLES);
    private static final Set<String> SAME = Set.of("boxed", "parallel", "sequential", "onClose");
    private static final Set<String> FILTERS = Set.of("filter", "takeWhile", "dropWhile");
    private static final int DEPTH = 18;

    private final MethodCallExpr terminal;
    private final LocalDefinitions definitions;
    private int remaining = 96;

    public ConstantStreamKeys(MethodCallExpr terminal) {
        this.terminal = terminal;
        this.definitions = new LocalDefinitions(terminal);
    }

    public static StreamValues.Equality equality(MethodCallExpr collector) {
        if (!(collector.getParentNode().orElse(null) instanceof MethodCallExpr collect)
                || !collect.getNameAsString().equals("collect") || collect.getScope().isEmpty()
                || collect.getArguments().size() != 1 || collect.getArgument(0) != collector) {
            return StreamValues.Equality.UNKNOWN;
        }
        String projection = projection(Nodes.unwrap(collector.getArgument(0)));
        if (projection == null) {
            return StreamValues.Equality.UNKNOWN;
        }
        StreamValues source = new ConstantStreamKeys(collect).stream(collect.getScope().orElseThrow(), 0);
        StreamValues result = source == null ? null : source.convert(projection);
        return result == null ? StreamValues.Equality.UNKNOWN : result.equality();
    }

    public StreamValues stream(Expression input, int depth) {
        if (depth >= DEPTH || --remaining < 0) {
            return null;
        }
        Expression current = LocalTypes.initialExpression(input);
        if (!(current instanceof MethodCallExpr call)) {
            List<Expression> choices = definitions.alternatives(current);
            return choices.size() == 1 ? stream(choices.getFirst(), depth + 1) : null;
        }
        String method = call.getNameAsString();
        int args = call.getArguments().size();
        if (method.equals("peek")) {
            return ArrayPeek.execute(call, terminal);
        }
        if (method.equals("of")) {
            return of(call);
        }
        if (method.equals("concat") && args == 2 && STREAMS.stream().anyMatch(type -> LibrarySymbols.on(call, type))) {
            StreamValues left = stream(call.getArgument(0), depth + 1);
            return left == null ? null : left.concat(stream(call.getArgument(1), depth + 1));
        }
        if ((method.equals("range") || method.equals("rangeClosed")) && args == 2) {
            return range(call);
        }
        if (method.equals("stream") && (args == 1 || args == 3) && LibrarySymbols.on(call, "java.util.Arrays")) {
            StreamValues values = StreamValues.of(FactoryInputs.array(call.getArgument(0), null, terminal), "");
            return values != null && args == 3 ? slice(values, call) : values;
        }
        Expression source = call.getScope().orElse(null);
        if (source == null) {
            return null;
        }
        if ((method.equals("stream") || method.equals("parallelStream")) && args == 0) {
            return ListStreamValues.read(source, terminal, 0);
        }
        StreamValues values = stream(source, depth + 1);
        if (values == null || SAME.contains(method)) {
            return values;
        }
        if (FILTERS.contains(method)) {
            return values.filtered();
        }
        return switch (method) {
            case "sorted", "unordered" -> values.unordered();
            case "distinct" -> values.distinct();
            case "asLongStream" -> values.convert("long");
            case "asDoubleStream" -> values.convert("double");
            case "limit", "skip" -> args == 1 ? slice(values, call) : null;
            case "map", "mapToObj" -> args == 1 ? map(values, call.getArgument(0)) : null;
            default -> null;
        };
    }

    public StreamValues of(MethodCallExpr factory) {
        if (LibrarySymbols.on(factory, STREAM)) {
            return StreamValues.of(FactoryInputs.arguments(factory, terminal), "");
        }
        String type = LibrarySymbols.on(factory, INTS) ? "int" : LibrarySymbols.on(factory, LONGS) ? "long"
                : LibrarySymbols.on(factory, DOUBLES) ? "double" : null;
        if (type == null) {
            return null;
        }
        if (factory.getArguments().size() == 1) {
            FactoryInputs array = FactoryInputs.array(factory.getArgument(0), null, terminal);
            if (array != null) {
                return StreamValues.of(array, type);
            }
        }
        return StreamValues.of(new FactoryInputs(factory.getArguments(), false, ""), type);
    }

    public static StreamValues slice(StreamValues values, MethodCallExpr call) {
        if (call.getArguments().size() == 3) {
            Long start = ConstantOperations.number(call.getArgument(1));
            Long end = ConstantOperations.number(call.getArgument(2));
            return start == null || end == null ? values.filtered() : values.subrange(start, end);
        }
        Long count = ConstantOperations.number(call.getArgument(0));
        if (count == null) {
            return values.filtered();
        }
        return call.getNameAsString().equals("skip") ? values.subrange(count, Long.MAX_VALUE) : values.subrange(0, count);
    }

    public static StreamValues range(MethodCallExpr call) {
        boolean ints = LibrarySymbols.on(call, INTS);
        if (!ints && !LibrarySymbols.on(call, LONGS)) {
            return null;
        }
        long count = StreamCardinality.rangeSize(call);
        Long start = ConstantOperations.number(call.getArgument(0));
        if (start == null || count < 0 || count > FactoryInputs.LIMIT) {
            return null;
        }
        List<Object> values = new ArrayList<>((int) count);
        for (int index = 0; index < count; index++) {
            values.add(FactoryInputs.convert(start + index, ints ? "int" : "long"));
        }
        return new StreamValues(values, true, true);
    }

    public static StreamValues map(StreamValues values, Expression key) {
        String conversion = projection(Nodes.unwrap(key));
        return conversion == null ? null : values.convert(conversion);
    }

    public static String projection(Expression key) {
        if (StreamKeySource.identity(key)) {
            return "";
        }
        if (key instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("valueOf")) {
            String owner = Nodes.text(reference.getScope());
            String type = owner.startsWith("java.lang.") ? owner.substring("java.lang.".length()) : owner;
            String conversion = switch (type) {
                case "String" -> "String";
                case "Integer" -> "int";
                case "Long" -> "long";
                case "Float" -> "float";
                case "Double" -> "double";
                default -> null;
            };
            if (conversion != null && LibraryTypes.compatible(reference.getScope(), type, "java.lang." + type)) {
                return conversion;
            }
        }
        if (key instanceof LambdaExpr lambda && lambda.getParameters().size() == 1
                && lambda.getExpressionBody().orElse(null) instanceof MethodCallExpr call
                && call.getNameAsString().equals("valueOf") && call.getArguments().size() == 1
                && LibrarySymbols.on(call, "java.lang.String")) {
            Expression input = Nodes.unwrap(call.getArgument(0));
            if (input.isNameExpr() && input.asNameExpr().getNameAsString().equals(lambda.getParameter(0).getNameAsString())) {
                return "String";
            }
        }
        return null;
    }
}
