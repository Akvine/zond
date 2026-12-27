package ru.akvine.zond.rules.support.algorithms;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.List;
import java.util.Set;

/** Диапазон и порядок именно тех данных, на которых вызывается двоичный поиск JDK. */
public final class SearchInput {
    private static final Set<String> READS = Set.of("get", "contains", "isEmpty", "size", "indexOf",
            "lastIndexOf", "getFirst", "getLast");
    private static final int MAX_ELEMENTS = 1024;

    private SearchInput() {
    }

    public record Order(boolean inversion, boolean found, int left, int right) {
        public static final Order UNKNOWN = new Order(false, false, -1, -1);
    }

    public static boolean jdk(MethodCallExpr call) {
        int count = call.getArguments().size();
        return call.getNameAsString().equals("binarySearch") && count >= 2 && count <= 5
                && (LibrarySymbols.qualified(call, "java.util.Arrays")
                || count <= 3 && LibrarySymbols.qualified(call, "java.util.Collections"));
    }

    public static void inspect(Review scan) {
        scan.calls("binarySearch").filter(SearchInput::jdk).forEach(call -> {
            Order order = order(call);
            if (order.inversion()) {
                scan.report(call, "Порядок элементов с индексами " + order.left() + " и " + order.right()
                        + " не соответствует порядку поиска. Отсортируйте диапазон с тем же компаратором.");
            }
        });
    }

    public static Order order(MethodCallExpr call) {
        Expression data = call.getArgument(0);
        List<Expression> items = elements(LocalTypes.initialExpression(data));
        int count = call.getArguments().size();
        if (items.isEmpty() || items.size() > MAX_ELEMENTS || !unchanged(data, call)) {
            return Order.UNKNOWN;
        }
        int start = count >= 4 ? bound(call.getArgument(1), data, items.size()) : 0;
        int end = count >= 4 ? bound(call.getArgument(2), data, items.size()) : items.size();
        int direction = count % 2 == 0 ? 1 : direction(call.getArgument(count - 1));
        if (start < 0 || start >= end || end > items.size() || direction == 0) {
            return Order.UNKNOWN;
        }
        Object key = literal(call.getArgument(count >= 4 ? 3 : 1));
        Object previous = null;
        boolean present = false;
        for (int i = start; i < end; i++) {
            Object value = literal(items.get(i));
            if (value == null || previous != null && previous.getClass() != value.getClass()) {
                return Order.UNKNOWN;
            }
            if (previous != null && compare(previous, value) * direction > 0) {
                return new Order(true, false, i - 1, i);
            }
            present |= value.equals(key);
            previous = value;
        }
        return new Order(false, present, -1, -1);
    }

    private static int direction(Expression value) {
        Expression source = LocalTypes.initialExpression(value);
        if (source.isNullLiteralExpr()) {
            return 1;
        }
        if (source instanceof MethodCallExpr order && order.getArguments().isEmpty()) {
            boolean comparator = LibrarySymbols.qualified(order, "java.util.Comparator");
            if (comparator && order.getNameAsString().equals("naturalOrder")) {
                return 1;
            }
            if ((comparator || LibrarySymbols.qualified(order, "java.util.Collections"))
                    && order.getNameAsString().equals("reverseOrder")) {
                return -1;
            }
        }
        return 0;
    }

    private static int bound(Expression value, Expression data, int length) {
        Expression actual = Nodes.unwrap(value);
        if (actual.isFieldAccessExpr() && actual.asFieldAccessExpr().getNameAsString().equals("length")
                && same(actual.asFieldAccessExpr().getScope(), data)) {
            return length;
        }
        Object number = literal(actual);
        return number instanceof Long amount && amount >= 0 && amount <= length ? amount.intValue() : -1;
    }

    public static Object literal(Expression expression) {
        Object value = ConstantValues.evaluate(LocalTypes.initialExpression(expression)).orElse(null);
        if (value instanceof Character letter) {
            return (long) letter;
        }
        if (value instanceof Long || value instanceof Integer || value instanceof Byte || value instanceof Short) {
            return ((Number) value).longValue();
        }
        return value instanceof String ? value : null;
    }

    private static int compare(Object left, Object right) {
        if (left instanceof Long first && right instanceof Long second) {
            return Long.compare(first, second);
        }
        return ((String) left).compareTo((String) right);
    }

    private static List<Expression> elements(Expression source) {
        if (source instanceof ArrayCreationExpr array && array.getInitializer().isPresent()) {
            return array.getInitializer().get().getValues();
        }
        if (source instanceof ArrayInitializerExpr values) {
            return values.getValues();
        }
        if (source instanceof ObjectCreationExpr creation && creation.getArguments().size() == 1
                && Set.of("ArrayList", "LinkedList").contains(creation.getType().getNameAsString())
                && creation.getArgument(0) instanceof MethodCallExpr factory) {
            return elements(factory);
        }
        if (source instanceof MethodCallExpr factory && (factory.getNameAsString().equals("of")
                && LibrarySymbols.qualified(factory, "java.util.List")
                || factory.getNameAsString().equals("asList") && LibrarySymbols.qualified(factory, "java.util.Arrays"))) {
            return factory.getArguments();
        }
        return List.of();
    }

    public static boolean same(Expression value, Expression data) {
        Node first = LocalTypes.aliasRoot(value).orElse(null);
        return first != null && first == LocalTypes.aliasRoot(data).orElse(null);
    }

    public static boolean unchanged(Expression data, Expression search) {
        Node body = Nodes.enclosingCallable(search).orElse(null);
        if (body == null || search.getBegin().isEmpty()) {
            return false;
        }
        for (AssignExpr set : body.findAll(AssignExpr.class)) {
            if (set.getBegin().filter(position -> position.isBefore(search.getBegin().get())).isPresent()
                    && set.getTarget() instanceof ArrayAccessExpr cell && same(cell.getName(), data)) {
                return false;
            }
        }
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (call.getBegin().isEmpty() || !call.getBegin().get().isBefore(search.getBegin().get())
                    || Nodes.isInside(search, call) || jdk(call)) {
                continue;
            }
            if (call.getArguments().stream().anyMatch(arg -> same(arg, data))
                    || !READS.contains(call.getNameAsString()) && call.getScope().filter(scope -> same(scope, data)).isPresent()) {
                return false;
            }
        }
        return true;
    }
}
