package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.TypeExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static ru.akvine.zond.rules.flow.FlowInitialValues.INTEGRAL_TYPES;

/** Эффекты JDK на содержимое массивов. Индексы и аргументы уже вычислены интерпретатором. */
public final class ArrayOperations {
    private static final String ARRAYS = "java.util.Arrays";

    private final ArrayContents arrays;

    public ArrayOperations(ArrayContents arrays) {
        this.arrays = arrays;
    }

    public FlowValue evaluate(MethodCallExpr call, FlowState state, FlowValue receiver, Sequence source,
                              List<FlowValue> args) {
        return switch (call.getNameAsString()) {
            case "fill" -> LibrarySymbols.on(call, ARRAYS) ? fill(call, state, args) : null;
            case "arraycopy" -> LibrarySymbols.on(call, "java.lang.System") ? transfer(call, state, args) : null;
            case "copyOf", "copyOfRange" -> args.size() >= 2 && LibrarySymbols.on(call, ARRAYS)
                    ? copy(call, state, args) : null;
            case "clone" -> cloneArray(call, state, receiver);
            case "toArray" -> source != null && (source.collection() || source.stream())
                    ? toArray(call, state, source, args) : null;
            case "set" -> source != null && source.kind() == Sequence.Kind.LIST
                    ? setThroughView(call, state, source, args) : null;
            default -> null;
        };
    }

    public static boolean valid(FlowValue index) {
        return index.isConstant() && index.min() >= 0 && index.min() <= Integer.MAX_VALUE;
    }

    public static boolean stableInputs(MethodCallExpr call) {
        for (int i = 1; i < call.getArguments().size(); i++) {
            if (call.getArgument(i).findFirst(AssignExpr.class).isPresent()) {
                return false;
            }
        }
        return true;
    }

    public static String name(Expression expression, FlowState state) {
        return FlowInterpreter.key(ArrayContents.original(expression), state);
    }

    public static FlowValue forget(FlowState state, String name) {
        if (name != null) {
            state.forgetObservations(name);
            state.heap.invalidate(name);
        }
        return FlowValue.unknown();
    }

    public FlowValue fill(MethodCallExpr call, FlowState state, List<FlowValue> args) {
        if (args.size() != 2 && args.size() != 4) {
            return null;
        }
        String target = name(call.getArgument(0), state);
        if (target == null || !stableInputs(call)) {
            return null;
        }
        boolean range = args.size() == 4;
        if (range && (!valid(args.get(1)) || !valid(args.get(2)))) {
            return forget(state, target);
        }
        long length = args.getFirst().length();
        long from = range ? args.get(1).min() : 0;
        long to = range ? args.get(2).min() : length;
        if (from > to || to > length || to - from > HeapState.MAX_PROPERTIES) {
            return forget(state, target);
        }
        FlowValue value = args.getLast();
        String alias = value.numeric() || value.fp() != null || value.isNull() ? null
                : name(call.getArgument(args.size() - 1), state);
        HeapState.Cell item = state.heap.element(value, null, alias);
        state.forgetObservations(target);
        state.heap.writeArray(target, (int) from, Collections.nCopies((int) (to - from), item), true);
        return FlowValue.unknown();
    }

    public FlowValue transfer(MethodCallExpr call, FlowState state, List<FlowValue> args) {
        if (args.size() != 5 || !stableInputs(call)) {
            return null;
        }
        String target = name(call.getArgument(2), state);
        if (target == null) {
            return null;
        }
        if (!valid(args.get(1)) || !valid(args.get(3)) || !valid(args.get(4))) {
            return forget(state, target);
        }
        long from = args.get(1).min();
        long to = args.get(3).min();
        long count = args.get(4).min();
        if (from + count > args.getFirst().length() || to + count > args.get(2).length()) {
            return forget(state, target);
        }
        // Также при совпадении массивов чтение должно закончиться раньше первой записи.
        List<HeapState.Cell> cells = arrays.snapshot(call.getArgument(0), state, (int) from, (int) (from + count));
        if (cells == null) {
            return forget(state, target);
        }
        state.forgetObservations(target);
        state.heap.writeArray(target, (int) to, cells, true);
        return FlowValue.unknown();
    }

    public FlowValue cloneArray(MethodCallExpr call, FlowState state, FlowValue receiver) {
        if (!call.getArguments().isEmpty() || receiver == null || receiver.length() == FlowValue.NO_LENGTH) {
            return null;
        }
        Expression source = call.getScope().orElseThrow();
        String type = arrays.staticType(source, state);
        if (!type.endsWith("[]")) {
            return null;
        }
        List<HeapState.Cell> cells = arrays.snapshot(source, state, 0, (int) receiver.length());
        return cells == null ? FlowValue.array(receiver.length(), call) : arrays.result(call, type, cells, null);
    }

    public FlowValue copy(MethodCallExpr call, FlowState state, List<FlowValue> args) {
        boolean range = call.getNameAsString().equals("copyOfRange");
        int required = range ? 3 : 2;
        if (args.size() < required || args.size() > required + 1 || !valid(args.get(1))
                || range && !valid(args.get(2)) || !stableInputs(call)) {
            return null;
        }
        Expression source = call.getArgument(0);
        String type = arrays.staticType(source, state);
        if (args.size() > required) {
            if (!(Nodes.unwrap(call.getArgument(required)) instanceof ClassExpr chosen)) {
                return null;
            }
            type = chosen.getType().asString();
        }
        if (!type.endsWith("[]") || args.getFirst().isNull()) {
            return null;
        }
        int from = range ? (int) args.get(1).min() : 0;
        int end = (int) args.get(required - 1).min();
        long length = args.getFirst().length();
        if (end < from || length != FlowValue.NO_LENGTH && from > length) {
            return null;
        }
        if (end - from > HeapState.MAX_PROPERTIES || length == FlowValue.NO_LENGTH) {
            return FlowValue.array(end - from, call);
        }
        List<HeapState.Cell> cells = arrays.snapshot(source, state, from, (int) Math.min(end, length));
        if (cells == null) {
            return FlowValue.array(end - from, call);
        }
        if (end > length) {
            cells = new ArrayList<>(cells);
            cells.addAll(Collections.nCopies((int) (end - length), padding(call, type)));
        }
        return arrays.result(call, type, cells, null);
    }

    public static HeapState.Cell padding(MethodCallExpr call, String type) {
        String component = type.substring(0, type.length() - 2);
        if (INTEGRAL_TYPES.contains(component)) {
            return HeapState.Cell.scalar(FlowValue.number(IntegralRange.constant(0, component.equals("long"))));
        }
        if (FloatingValue.supports(component)) {
            return HeapState.Cell.scalar(FlowValue.floating(FloatingValue.of(0, component.equals("float"))));
        }
        return HeapState.Cell.scalar(component.equals("boolean") ? FlowValue.unknown()
                : FlowValue.nullValue("дополнительная ячейка копии массива", call));
    }

    public FlowValue toArray(MethodCallExpr call, FlowState state, Sequence source, List<FlowValue> args) {
        if (args.size() > 1 || source.unordered() && source.values().size() > 1) {
            return null;
        }
        List<HeapState.Cell> cells = source.values().stream().map(HeapState.Cell::scalar).toList();
        if (args.isEmpty()) {
            return arrays.result(call, "Object[]", cells, null);
        }
        Expression input = Nodes.unwrap(call.getArgument(0));
        if (input instanceof MethodReferenceExpr factory && factory.getIdentifier().equals("new")
                && factory.getScope() instanceof TypeExpr component && component.getType().isArrayType()) {
            return arrays.result(call, component.getType().asString(), cells, null);
        }
        String type = arrays.staticType(input, state);
        long length = args.getFirst().length();
        if (!type.endsWith("[]") || length == FlowValue.NO_LENGTH || source.stream()) {
            return null;
        }
        if (length < cells.size()) {
            return arrays.result(call, type, cells, null);
        }
        String target = name(input, state);
        if (length > HeapState.MAX_PROPERTIES) {
            return forget(state, target);
        }
        List<HeapState.Cell> values = new ArrayList<>(cells);
        if (length > cells.size()) {
            values.add(HeapState.Cell.scalar(FlowValue.nullValue("конец коллекции в переданном массиве", call)));
        }
        if (target != null) {
            state.forgetObservations(target);
            state.heap.writeArray(target, 0, values, true);
        }
        if (length > values.size()) {
            List<HeapState.Cell> tail = arrays.snapshot(input, state, values.size(), (int) length);
            if (tail == null) {
                return null;
            }
            values.addAll(tail);
        }
        return arrays.result(call, type, values, target);
    }

    /** Для Arrays.asList(a).set(...) нет локальной ссылки на представление, но массив меняется. */
    public FlowValue setThroughView(MethodCallExpr call, FlowState state, Sequence list, List<FlowValue> args) {
        Expression scope = call.getScope().map(Nodes::unwrap).orElse(null);
        if (args.size() != 2 || !(scope instanceof MethodCallExpr view)
                || !view.getNameAsString().equals("asList") || view.getArguments().size() != 1
                || !LibrarySymbols.on(view, ARRAYS)) {
            return null;
        }
        Expression input = view.getArgument(0);
        String target = name(input, state);
        if (target == null || !ArrayContents.spreads(view, arrays.staticType(input, state))) {
            return null;
        }
        if (!valid(args.getFirst()) || args.getFirst().min() >= list.values().size() || !stableInputs(call)) {
            return forget(state, target);
        }
        int index = (int) args.getFirst().min();
        state.forgetObservations(target);
        state.heap.write(target, "[" + index + "]", args.getLast());
        return list.values().get(index);
    }
}
