package ru.akvine.zond.rules.support.text;

import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.FactoryInputs;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalIndex;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.List;

/** Точная позиция в локальном массиве либо неизменяемой коллекции. Соседние элементы не смешиваются. */
public final class StringElements {
    private static final int MAX_ENTRIES = 128;

    private StringElements() {
    }

    public record Cells(Expression index, List<Expression> values) {
        public Expression selected(Expression key, ArgumentFacts facts) {
            return select(values, StringElements.index(key, facts));
        }
    }

    /** Переменный индекс разрешается после подстановки аргументов вызывающего метода. */
    public static Cells cells(Expression access) {
        if (access instanceof ArrayAccessExpr array) {
            FactoryInputs cells = FactoryInputs.array(array.getName(), null, array);
            return cells == null ? null : new Cells(array.getIndex(), cells.values());
        }
        if (access instanceof MethodCallExpr call && call.getNameAsString().equals("get")
                && call.getArguments().size() == 1 && call.getScope().isPresent()
                && LocalTypes.initialExpression(call.getScope().get()) instanceof MethodCallExpr factory) {
            List<Expression> values = list(factory);
            if (values != null) {
                return new Cells(call.getArgument(0), values);
            }
        }
        return null;
    }

    public static List<Expression> list(MethodCallExpr factory) {
        String method = factory.getNameAsString();
        if (method.equals("of") && LibrarySymbols.on(factory, "java.util.List")) {
            return FactoryInputs.arguments(factory).values();
        }
        if (method.equals("singletonList") && LibrarySymbols.on(factory, "java.util.Collections")) {
            return factory.getArguments();
        }
        return null;
    }

    public static Expression element(ArrayAccessExpr access, ArgumentFacts facts) {
        int position = index(access.getIndex(), facts);
        if (position < 0 || position >= FactoryInputs.LIMIT) {
            return null;
        }
        FactoryInputs cells = FactoryInputs.array(access.getName(), null, access);
        return cells == null ? null : select(cells.values(), position);
    }

    public static Expression element(MethodCallExpr call, ArgumentFacts facts) {
        String name = call.getNameAsString();
        if (!name.equals("get") && !name.equals("getFirst") && !name.equals("getLast") && !name.equals("getOrDefault")
                || call.getScope().isEmpty()
                || !(LocalTypes.initialExpression(call.getScope().get()) instanceof MethodCallExpr factory)) {
            return null;
        }
        String method = factory.getNameAsString();
        if (method.equals("of") && LibrarySymbols.on(factory, "java.util.Map")
                || method.equals("singletonMap") && LibrarySymbols.on(factory, "java.util.Collections")) {
            return entry(call, factory, facts);
        }
        List<Expression> elements = list(factory);
        if (elements == null) {
            return null;
        }
        if (call.getArguments().isEmpty()) {
            return switch (name) {
                case "getFirst" -> select(elements, 0);
                case "getLast" -> select(elements, elements.size() - 1);
                default -> null;
            };
        }
        if (call.getArguments().size() != 1 || !name.equals("get")) {
            return null;
        }
        return select(elements, index(call.getArgument(0), facts));
    }

    public static Expression entry(MethodCallExpr call, MethodCallExpr map, ArgumentFacts facts) {
        boolean fallback = call.getNameAsString().equals("getOrDefault");
        if (!(call.getNameAsString().equals("get") || fallback) || call.getArguments().size() != (fallback ? 2 : 1)
                || map.getArguments().size() > MAX_ENTRIES * 2 || map.getArguments().size() % 2 != 0
                || !(facts.constant(call.getArgument(0)).orElse(null) instanceof String key)) {
            return null;
        }
        Expression result = null;
        for (int i = 0; i < map.getArguments().size(); i += 2) {
            if (!(facts.constant(map.getArgument(i)).orElse(null) instanceof String candidate)) {
                return null;
            }
            if (candidate.equals(key)) {
                if (result != null) {
                    return null;
                }
                result = map.getArgument(i + 1);
            }
        }
        return result == null && fallback ? call.getArgument(1) : result;
    }

    public static int index(Expression expression, ArgumentFacts facts) {
        Object value = facts.constant(expression).orElse(null);
        if (value == null) {
            value = LocalIndex.exact(expression, facts);
        }
        return value instanceof Number number && number.longValue() >= 0 && number.longValue() <= Integer.MAX_VALUE
                && !(value instanceof Double) && !(value instanceof Float) ? number.intValue() : -1;
    }

    public static Expression select(List<Expression> values, int index) {
        return index >= 0 && index < values.size() ? values.get(index) : null;
    }
}
