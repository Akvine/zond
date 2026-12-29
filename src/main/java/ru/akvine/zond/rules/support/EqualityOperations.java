package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.text.TextValues;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** Аргументы, по которым стандартная библиотека сравнивает объекты или вычисляет их hashCode. */
public final class EqualityOperations {
    private static final String SET = "java.util.Set";
    private static final String LIST = "java.util.List";
    private static final String MAP = "java.util.Map";
    private static final int MAX_ELEMENTS = 128;
    private static final Set<String> PREDICATES = Set.of("anyMatch", "allMatch", "noneMatch", "filter", "removeIf");
    private static final Set<String> FACTORIES = Set.of("of", "ofEntries", "copyOf", "hash", "hashCode",
            "frequency", "deepEquals", "equals");

    private EqualityOperations() {
    }

    public static boolean candidate(String name) {
        return FACTORIES.contains(name) || PREDICATES.contains(name);
    }

    public static void inspect(MethodCallExpr call, Consumer<Expression> operand, Consumer<Expression> elements) {
        String name = call.getNameAsString();
        int count = call.getArguments().size();
        if (count > MAX_ELEMENTS) {
            return;
        }
        if (name.equals("hashCode") && count == 0) {
            call.getScope().ifPresent(operand);
        } else if (count == 1 && PREDICATES.contains(name)) {
            test(call, operand);
        } else if (name.equals("of") && count >= 2 && LibrarySymbols.on(call, SET)) {
            call.getArguments().forEach(operand);
        } else if (name.equals("of") && count >= 4 && count % 2 == 0 && LibrarySymbols.on(call, MAP)) {
            for (int i = 0; i < count; i += 2) {
                operand.accept(call.getArgument(i));
            }
        } else if (name.equals("ofEntries") && count >= 2 && LibrarySymbols.on(call, MAP)) {
            for (Expression argument : call.getArguments()) {
                Expression entry = LocalTypes.initialExpression(argument);
                if (entry instanceof MethodCallExpr pair && pair.getNameAsString().equals("entry")
                        && pair.getArguments().size() == 2 && LibrarySymbols.on(pair, MAP)) {
                    operand.accept(pair.getArgument(0));
                }
            }
        } else if (name.equals("copyOf") && count == 1 && LibrarySymbols.on(call, SET)) {
            elements.accept(call.getArgument(0));
        } else if (name.equals("frequency") && count == 2 && LibrarySymbols.on(call, "java.util.Collections")) {
            operand.accept(call.getArgument(1));
        } else if ((name.equals("hash") || name.equals("hashCode")) && LibrarySymbols.on(call, "java.util.Objects")) {
            call.getArguments().forEach(operand);
        } else if ((name.equals("deepEquals") || name.equals("equals")) && count == 2
                && LibrarySymbols.on(call, "java.util.Arrays")) {
            compare(arrays(call.getArgument(0)), arrays(call.getArgument(1)), operand);
        } else if (name.equals("equals") && count == 1 && call.getScope().isPresent()) {
            compare(list(call.getScope().orElseThrow()), list(call.getArgument(0)), operand);
        }
    }

    public static void test(MethodCallExpr call, Consumer<Expression> operand) {
        Expression predicate = LocalTypes.initialExpression(call.getArgument(0));
        Expression target;
        if (predicate instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("equals")) {
            target = reference.getScope();
        } else if (predicate instanceof MethodCallExpr factory && factory.getNameAsString().equals("isEqual")
                && factory.getArguments().size() == 1 && LibrarySymbols.on(factory, "java.util.function.Predicate")) {
            target = factory.getArgument(0);
        } else {
            return;
        }
        Expression scope = call.getScope().orElse(null);
        if (scope == null || LazyPipeline.dormant(call) || !IterationBounds.isStream(scope)
                && !(call.getNameAsString().equals("removeIf") && EqualityElements.element(scope).isPresent())) {
            return;
        }
        operand.accept(target);
    }

    public static List<? extends Expression> arrays(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        if (value.isArrayCreationExpr()) {
            value = value.asArrayCreationExpr().getInitializer().orElse(null);
        }
        return value instanceof ArrayInitializerExpr array ? array.getValues() : List.of();
    }

    public static List<? extends Expression> list(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        return value instanceof MethodCallExpr call && call.getNameAsString().equals("of")
                && LibrarySymbols.on(call, LIST) ? call.getArguments() : List.of();
    }

    public static void compare(List<? extends Expression> first, List<? extends Expression> second,
                               Consumer<Expression> operand) {
        if (first.size() != second.size() || first.size() > MAX_ELEMENTS) {
            return;
        }
        for (int i = 0; i < first.size(); i++) {
            if (!TextValues.same(first.get(i), second.get(i))) {
                operand.accept(first.get(i));
                operand.accept(second.get(i));
                return;
            }
        }
    }

    public static boolean singletonSelf(Expression collection, Expression key) {
        Expression source = LocalTypes.initialExpression(collection);
        return source instanceof MethodCallExpr call && call.getNameAsString().equals("singleton")
                && LibrarySymbols.on(call, "java.util.Collections") && call.getArguments().size() == 1
                && TextValues.same(call.getArgument(0), key);
    }
}
