package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static ru.akvine.zond.rules.flow.FlowInitialValues.INTEGRAL_TYPES;

/** Элементы массива в момент вызова. Выражения инициализатора никогда не вычисляются повторно. */
public final class ArrayContents {
    public record Element(FlowValue value, SmtFormula.Term term, String alias) {
    }

    public record Result(String type, List<HeapState.Cell> contents, String alias) {
    }

    private static final Set<String> PRIMITIVE_ARRAYS = Set.of(
            "byte[]", "short[]", "char[]", "int[]", "long[]", "float[]", "double[]", "boolean[]");

    private final ExpressionValues<ArrayInitializerExpr, List<Element>> initialized = new ExpressionValues<>();

    private final ExpressionValues<MethodCallExpr, Result> results = new ExpressionValues<>();

    public void forget(MethodCallExpr call) {
        results.remove(call);
    }

    public FlowValue result(MethodCallExpr call, String type, List<HeapState.Cell> elements, String alias) {
        results.put(call, new Result(type, List.copyOf(elements), alias));
        return FlowValue.array(elements.size(), call);
    }

    public boolean bind(String name, MethodCallExpr call, FlowState state) {
        Result result = results.get(call);
        if (result == null) {
            return false;
        }
        if (result.alias() != null) {
            state.heap.alias(name, result.alias());
        } else {
            state.heap.allocate(name, result.type(), -1, null);
            state.heap.fresh(name);
            state.heap.writeArray(name, 0, result.contents(), false);
        }
        return true;
    }

    public void remember(ArrayInitializerExpr source, List<Element> values) {
        initialized.put(source, values);
    }

    public List<Element> elements(ArrayInitializerExpr source) {
        return initialized.get(source);
    }

    public static String type(ArrayCreationExpr array) {
        return array.getElementType().asString() + "[]".repeat(array.getLevels().size());
    }

    public static FlowValue initialValue(ArrayCreationExpr array) {
        if (array.getLevels().size() > 1) {
            return array.getLevels().get(1).getDimension().isPresent()
                    ? FlowValue.notNull("вложенный массив создан", array)
                    : FlowValue.nullValue("вложенный массив не создан", array);
        }
        String element = array.getElementType().asString();
        if (INTEGRAL_TYPES.contains(element)) {
            return FlowValue.number(IntegralRange.constant(0, "long".equals(element)));
        }
        if (FloatingValue.supports(element)) {
            return FlowValue.floating(FloatingValue.of(0, "float".equals(element)));
        }
        return array.getElementType().isPrimitiveType() ? FlowValue.unknown()
                : FlowValue.nullValue("элемент нового массива", array);
    }

    public static Expression original(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        while (value instanceof CastExpr cast) {
            value = Nodes.unwrap(cast.getExpression());
        }
        return value;
    }

    public String staticType(Expression argument, FlowState state) {
        Expression input = Nodes.unwrap(argument);
        if (input instanceof ArrayCreationExpr array) {
            return type(array);
        }
        if (input instanceof CastExpr cast) {
            return cast.getType().asString();
        }
        if (input instanceof MethodCallExpr call && results.get(call) != null) {
            return results.get(call).type();
        }
        String declared = LocalTypes.typeOf(input).orElse("");
        if (!declared.isEmpty() && !declared.equals("var")) {
            return declared;
        }
        if (input instanceof MethodCallExpr call) {
            MethodDeclaration declaration = state.accessorTarget(call);
            if (declaration != null) {
                return declaration.getType().asString();
            }
        }
        String name = FlowInterpreter.key(input, state);
        String runtime = name == null ? null : state.heap.runtimeType(name);
        return runtime == null ? "" : runtime;
    }

    public static boolean referenceArray(String type) {
        return type.endsWith("[]") && !PRIMITIVE_ARRAYS.contains(type);
    }

    /** Перегрузка выбирается по статическому типу, в том числе при явном параметре типа метода. */
    public static boolean spreads(MethodCallExpr call, String type) {
        if (!referenceArray(type)) {
            return false;
        }
        if (call.getNameAsString().equals("ofEntries")) {
            return true;
        }
        int expectedRank = call.getTypeArguments().filter(types -> types.size() == 1)
                .map(types -> types.get(0).getArrayLevel()).orElse(0);
        int rank = 0;
        while (type.endsWith("[]")) {
            rank++;
            type = type.substring(0, type.length() - 2);
        }
        // int[][] совместим с Object[] и c T[] при T = int[], но не с Object[][].
        boolean primitiveTarget = call.getTypeArguments().filter(types -> types.size() == 1)
                .map(types -> types.get(0).getElementType().isPrimitiveType()).orElse(false);
        if (!primitiveTarget && PRIMITIVE_ARRAYS.contains(type + "[]")) {
            rank--;
        }
        return rank > expectedRank;
    }

    public List<HeapState.Cell> snapshot(Expression input, FlowState state, int start, int end) {
        if (start < 0 || start > end || end - start > HeapState.MAX_PROPERTIES) {
            return null;
        }
        Expression source = original(input);
        if (source instanceof MethodCallExpr call && results.get(call) != null) {
            List<HeapState.Cell> items = results.get(call).contents();
            return end > items.size() ? null : items.subList(start, end);
        }
        if (source instanceof ArrayCreationExpr creation) {
            if (creation.getInitializer().isEmpty()) {
                return Collections.nCopies(end - start, HeapState.Cell.scalar(initialValue(creation)));
            }
            List<Element> values = elements(creation.getInitializer().orElseThrow());
            if (values == null || end > values.size()) {
                return null;
            }
            return values.subList(start, end).stream()
                    .map(item -> state.heap.element(item.value(), item.term(), item.alias())).toList();
        }
        String name = FlowInterpreter.key(source, state);
        if (name == null) {
            return null;
        }
        List<HeapState.Cell> result = new ArrayList<>(end - start);
        for (int i = start; i < end; i++) {
            HeapState.Cell item = state.heap.read(name, "[" + i + "]");
            result.add(item == null ? HeapState.Cell.scalar(FlowValue.unknown()) : item);
        }
        return result;
    }

    public List<FlowValue> read(Expression input, FlowState state, long start, long end) {
        if (start < 0 || start > end || end - start > HeapState.MAX_PROPERTIES) {
            return null;
        }
        Expression source = original(input);
        if (source instanceof MethodCallExpr call && results.get(call) != null) {
            List<HeapState.Cell> items = results.get(call).contents();
            return end > items.size() ? null : items.subList((int) start, (int) end).stream()
                    .map(HeapState.Cell::value).toList();
        }
        if (source instanceof ArrayCreationExpr creation) {
            if (creation.getInitializer().isEmpty()) {
                return Collections.nCopies((int) (end - start), initialValue(creation));
            }
            List<Element> elements = elements(creation.getInitializer().orElseThrow());
            if (elements == null || end > elements.size()) {
                return null;
            }
            return elements.subList((int) start, (int) end).stream().map(Element::value).toList();
        }
        String name = FlowInterpreter.key(source, state);
        if (name == null) {
            return null;
        }
        List<FlowValue> result = new ArrayList<>((int) (end - start));
        for (long i = start; i < end; i++) {
            FlowValue value = state.heap.property(name, "[" + i + "]");
            if (value == null) {
                return null;
            }
            result.add(value);
        }
        return result;
    }

    public FlowValue element(Expression input, FlowState state, FlowValue index, long length) {
        if (!index.numeric() || index.min() < 0 || index.max() >= length
                || index.max() - index.min() >= HeapState.MAX_PROPERTIES) {
            return FlowValue.unknown();
        }
        Expression source = original(input);
        if (source instanceof MethodCallExpr call) {
            Result result = results.get(call);
            if (result != null && result.alias() != null) {
                return range(state, result.alias(), index);
            }
        }
        List<FlowValue> values = read(input, state, index.min(), index.max() + 1);
        if (values == null) {
            return FlowValue.unknown();
        }
        FlowValue joined = null;
        for (int i = 0; i < values.size(); i++) {
            if (index.range().contains(index.min() + i)) {
                FlowValue value = values.get(i);
                joined = joined == null ? value : joined.join(value);
            }
        }
        return joined == null ? FlowValue.unknown() : joined;
    }

    /** Для небольшого диапазона объединяем только достижимые ячейки. */
    public static FlowValue range(FlowState state, String owner, FlowValue index) {
        FlowValue joined = null;
        for (long i = index.min(); i <= index.max(); i++) {
            if (index.range().contains(i)) {
                FlowValue value = state.heap.property(owner, "[" + i + "]");
                if (value == null) {
                    return FlowValue.unknown();
                }
                joined = joined == null ? value : joined.join(value);
            }
        }
        return joined == null ? FlowValue.unknown() : joined;
    }
}
