package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static ru.akvine.zond.rules.flow.Sequence.Kind.LIST;
import static ru.akvine.zond.rules.flow.Sequence.Kind.MAP;
import static ru.akvine.zond.rules.flow.Sequence.Kind.PRIMITIVE_OPTIONAL;
import static ru.akvine.zond.rules.flow.Sequence.Kind.SET;
import static ru.akvine.zond.rules.flow.Sequence.Kind.STREAM;

/** Фабрики конечных последовательностей JDK. Для представлений сохраняется связь с источником. */
public final class JdkSequences {
    private static final Set<String> OPTIONALS = Set.of("OptionalInt", "OptionalDouble", "OptionalLong");

    private JdkSequences() {
    }

    public static Sequence factory(MethodCallExpr call, List<FlowValue> args, FlowState state,
                                   Function<Expression, Sequence> inputs) {
        String method = call.getNameAsString();
        return switch (method) {
            case "singleton", "singletonList", "singletonMap", "nCopies", "emptyList", "emptySet", "emptyMap" ->
                    LibrarySymbols.qualified(call, "java.util.Collections") ? collection(call, method, args) : null;
            case "asList", "stream" -> LibrarySymbols.qualified(call, "java.util.Arrays")
                    ? array(call, method, args, state) : null;
            case "empty", "of" -> direct(call, method, args);
            case "unmodifiableList", "unmodifiableSet", "unmodifiableMap" ->
                    args.size() == 1 && LibrarySymbols.qualified(call, "java.util.Collections")
                            ? inputs.apply(call.getArgument(0)) : null;
            case "concat" -> concat(call, inputs);
            case "ofNullable" -> nullableStream(call, args);
            default -> null;
        };
    }

    private static Sequence direct(MethodCallExpr call, String method, List<FlowValue> args) {
        if (call.getScope().isEmpty() && args.size() <= Sequence.LIMIT
                && LibrarySymbols.qualified(call, "java.util.stream.Stream")) {
            if (args.size() == 1 && (args.getFirst().length() != FlowValue.NO_LENGTH
                    || call.getArgument(0).isNullLiteralExpr()
                    || LocalTypes.typeOf(call.getArgument(0)).orElse("").endsWith("[]"))) {
                return null;
            }
            return new Sequence(STREAM, args);
        }
        return primitiveOptional(call, method, args);
    }

    private static Sequence concat(MethodCallExpr call, Function<Expression, Sequence> inputs) {
        if (call.getArguments().size() != 2 || !LibrarySymbols.qualified(call, "java.util.stream.Stream")) {
            return null;
        }
        Sequence first = inputs.apply(call.getArgument(0));
        Sequence second = inputs.apply(call.getArgument(1));
        if (first == null || second == null || !first.stream() || !second.stream()
                || first.values().size() + second.values().size() > Sequence.LIMIT) {
            return null;
        }
        List<FlowValue> values = new ArrayList<>(first.values());
        values.addAll(second.values());
        boolean ordered = first.kind() == STREAM && second.kind() == STREAM;
        return new Sequence(ordered ? STREAM : Sequence.Kind.UNORDERED_STREAM, values);
    }

    private static Sequence collection(MethodCallExpr call, String method, List<FlowValue> args) {
        return switch (method) {
            case "singleton" -> args.size() == 1 ? Containers.singleton(call, args, SET) : null;
            case "singletonMap" -> args.size() == 2 ? Containers.singleton(call, args, MAP) : null;
            case "singletonList" -> args.size() == 1 ? new Sequence(LIST, args) : null;
            case "emptyList" -> args.isEmpty() ? new Sequence(LIST, args) : null;
            case "emptySet" -> args.isEmpty() ? new Sequence(SET, args) : null;
            case "emptyMap" -> args.isEmpty() ? new Sequence(MAP, args) : null;
            case "nCopies" -> copies(args);
            default -> null;
        };
    }

    private static Sequence copies(List<FlowValue> args) {
        if (args.size() != 2 || !args.getFirst().isConstant()) {
            return null;
        }
        long count = args.getFirst().min();
        if (count < 0 || count > Sequence.LIMIT) {
            return null;
        }
        return new Sequence(LIST, Collections.nCopies((int) count, args.getLast()));
    }

    private static Sequence array(MethodCallExpr call, String method, List<FlowValue> args, FlowState state) {
        boolean list = method.equals("asList");
        boolean slice = !list && args.size() == 3;
        if (!slice && args.size() != 1) {
            return list && args.size() <= Sequence.LIMIT ? new Sequence(LIST, args) : null;
        }
        FlowValue value = args.getFirst();
        Expression input = Nodes.unwrap(call.getArgument(0));
        long length = value.length();
        if (length == FlowValue.NO_LENGTH) {
            if (!list || input.isNullLiteralExpr() || LocalTypes.typeOf(input).orElse("").endsWith("[]")) {
                return null;
            }
            return value.isNotNull() || input.isCastExpr() ? new Sequence(LIST, args) : null;
        }
        String name = FlowInterpreter.key(input, state);
        if (name == null || !list && !consumedImmediately(call)) {
            return null;
        }
        // Arrays.asList(int[]) создаёт список из одного массива.
        String type = LocalTypes.typeOf(input).orElse("");
        if (list && (!type.endsWith("[]") || Set.of("byte[]", "short[]", "char[]", "int[]", "long[]",
                "float[]", "double[]", "boolean[]").contains(type))) {
            return null;
        }
        if (slice && (!args.get(1).isConstant() || !args.get(2).isConstant())) {
            return null;
        }
        long start = slice ? args.get(1).min() : 0;
        long end = slice ? args.get(2).min() : length;
        if (start < 0 || start > end || end > length || end - start > Sequence.LIMIT) {
            return null;
        }
        List<FlowValue> elements = new ArrayList<>((int) (end - start));
        for (long i = start; i < end; i++) {
            FlowValue element = state.heap.property(name, "[" + i + "]");
            if (element == null) {
                return null;
            }
            elements.add(element);
        }
        return new Sequence(list ? LIST : STREAM, elements);
    }

    public static boolean bindView(String name, Expression source, Sequence items, FlowState state) {
        if (items == null || !(source instanceof MethodCallExpr call) || call.getArguments().size() != 1) {
            return false;
        }
        String method = call.getNameAsString();
        if (!method.equals("asList") && !method.startsWith("unmodifiable")) {
            return false;
        }
        String original = FlowInterpreter.key(Nodes.unwrap(call.getArgument(0)), state);
        if (original == null) {
            return false;
        }
        if (method.equals("asList") && state.get(original).length() != FlowValue.NO_LENGTH) {
            state.heap.bindView(name, original, items.values().size());
            return true;
        }
        if (method.startsWith("unmodifiable")) {
            state.heap.bindView(name, original, -1);
            return true;
        }
        return false;
    }

    private static boolean consumedImmediately(MethodCallExpr call) {
        return call.getParentNode().orElse(null) instanceof MethodCallExpr use
                && use.getScope().orElse(null) == call;
    }

    private static Sequence nullableStream(MethodCallExpr call, List<FlowValue> args) {
        if (args.size() != 1 || !LibrarySymbols.qualified(call, "java.util.stream.Stream")) {
            return null;
        }
        FlowValue value = args.getFirst();
        if (value.isNull()) {
            return new Sequence(STREAM, List.of());
        }
        return value.isNotNull() ? new Sequence(STREAM, args) : null;
    }

    private static Sequence primitiveOptional(MethodCallExpr call, String method, List<FlowValue> args) {
        if (args.size() != (method.equals("of") ? 1 : 0)) {
            return null;
        }
        Expression scope = call.getScope().orElse(null);
        if (scope != null && !OPTIONALS.contains(Nodes.text(scope).replace("java.util.", ""))) {
            return null;
        }
        for (String type : OPTIONALS) {
            if (LibrarySymbols.qualified(call, "java.util." + type)) {
                return new Sequence(PRIMITIVE_OPTIONAL, args);
            }
        }
        return null;
    }
}
