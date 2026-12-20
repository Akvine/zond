package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import ru.akvine.zond.rules.support.LocalTypes;
import static ru.akvine.zond.rules.flow.FlowAccessPaths.key;
import static ru.akvine.zond.rules.flow.FlowAccessPaths.isStaticStyle;

/** Контракты библиотечных вызовов. Применение переходов управления остаётся в интерпретаторе. */
public final class FlowLibraryCalls {
    private FlowLibraryCalls() {}

    public static final Set<String> MATH_TYPES =
            Set.of("Math", "StrictMath", "java.lang.Math", "java.lang.StrictMath");
    private static final Set<String> SIZE_METHODS = Set.of("size", "length");
    private static final Set<String> SIZED_TYPES = Set.of(
            "String",
            "StringBuilder",
            "StringBuffer",
            "CharSequence",
            "Collection",
            "Iterable",
            "Queue",
            "Deque",
            "Stack",
            "Vector",
            "BitSet",
            "File",
            "Path");
    // ArrayList, HashMap, LinkedHashSet, ConcurrentLinkedQueue и массивы
    private static final Pattern SIZED_SUFFIX = Pattern.compile("(List|Set|Map|Queue|Deque|Collection|\\[])$");
    private static final Set<String> INDEX_CONSUMERS = Set.of("charAt", "substring");
    private static final String OR_ELSE = "orElse";
    // throwNotFound(id), rethrow(e), sneakyThrow(e): метод только бросает исключение (но не throwIfInvalid(x))
    private static final Pattern THROWING_HELPER =
            Pattern.compile("(re)?throw(?!If|When|Unless|On)[A-Z]\\w*|rethrow|sneakyThrow");

    public enum Action {
        VALUE, NEVER_RETURNS, THROWS, CHECK_INDEX
    }

    public record Result(Action action, FlowValue value) {
        public static Result returned(FlowValue value) {
            return new Result(Action.VALUE, value);
        }

        public static Result action(Action action) {
            return new Result(action, FlowValue.unknown());
        }
    }

    // Пользовательские length() и size() могут возвращать отрицательное число или null.
    private static boolean hasSizeContract(Expression scope) {
        return LocalTypes.typeOf(scope)
                .filter(type ->
                        SIZED_TYPES.contains(type) || SIZED_SUFFIX.matcher(type).find())
                .isPresent();
    }

    // Методы JDK и библиотек, поведение которых известно заранее
    private static FlowValue mathCall(String method, List<FlowValue> arguments) {
        if (arguments.isEmpty() || !arguments.getFirst().numeric()) {
            return FlowValue.unknown();
        }
        IntegralRange a = arguments.getFirst().range();
        if ("abs".equals(method) && arguments.size() == 1) {
            if (a.single()) {
                return FlowValue.number(IntegralRange.constant(Math.abs(a.min()), a.wide()));
            }
            if (a.min() == IntegralRange.full(a.wide()).min()) {
                return FlowValue.number(IntegralRange.full(a.wide()));
            }
            long low = a.min() >= 0 ? a.min() : a.max() <= 0 ? -a.max() : 0;
            return FlowValue.number(IntegralRange.of(low, Math.max(-a.min(), a.max()), a.wide()));
        }
        if (arguments.size() != 2 || !arguments.get(1).numeric()) {
            return FlowValue.unknown();
        }
        IntegralRange b = arguments.get(1).range();
        boolean wide = a.wide() || b.wide();
        return switch (method) {
            case "min" -> FlowValue.number(
                    IntegralRange.of(Math.min(a.min(), b.min()), Math.min(a.max(), b.max()), wide));
            case "max" -> FlowValue.number(
                    IntegralRange.of(Math.max(a.min(), b.min()), Math.max(a.max(), b.max()), wide));
            case "floorMod" -> {
                if (b.contains(0)) {
                    yield FlowValue.number(IntegralRange.full(b.wide()));
                }
                if (a.single() && b.single()) {
                    yield FlowValue.number(IntegralRange.constant(Math.floorMod(a.min(), b.min()), b.wide()));
                }
                yield FlowValue.number(
                        IntegralRange.of(b.min() < 0 ? b.min() + 1 : 0, b.max() > 0 ? b.max() - 1 : 0, b.wide()));
            }
            default -> FlowValue.unknown();
        };
    }

    public static Result evaluate(MethodCallExpr call, String method, List<FlowValue> arguments,
                                  FlowState state, FlowExpressionText expressionText) {
        if (call.getScope().isPresent()
                && key(call.getScope().get(), state) == null
                && MATH_TYPES.contains(expressionText.typeName(call.getScope().get()))) {
            return Result.returned(mathCall(method, arguments));
        }
        if (FlowLibrary.assertsNotNull(method) && isStaticStyle(call, state) && !arguments.isEmpty()) {
            Expression first = call.getArgument(0);
            String variable = key(first, state);
            if (variable != null) {
                state.refine(
                        variable,
                        arguments
                                .get(0)
                                .withNullness(
                                        FlowValue.Nullness.NOT_NULL, "значение проверено вызовом " + method, call));
            }
            return Result.returned(FlowValue.notNull("значение проверено вызовом " + method, call));
        }
        if (FlowLibrary.neverReturns(method) && isStaticStyle(call, state)) {
            return Result.action(Action.NEVER_RETURNS);
        }
        // ctxt.reportBadDefinition(...) в Jackson, throwNotFound(id) без видимого тела: выполнение дальше не идет.
        // Это догадка по имени, поэтому о недостижимом коде после такого вызова не сообщаем
        boolean isThrowingHelper = THROWING_HELPER.matcher(method).matches()
                && isStaticStyle(call, state)
                && call.getParentNode().filter(ExpressionStmt.class::isInstance).isPresent();
        if (FlowLibrary.alwaysThrows(method) || isThrowingHelper) {
            return Result.action(Action.THROWS);
        }
        if (OR_ELSE.equals(method) && arguments.size() == 1 && arguments.get(0).isNull()) {
            return Result.returned(FlowValue.maybeNull("orElse(null) возвращает null, когда значения нет", call));
        }
        if (SearchIndex.appliesTo(call)) {
            return Result.returned(SearchIndex.resultOf(call));
        }
        if (SIZE_METHODS.contains(method)
                && arguments.isEmpty()
                && call.getScope().isPresent()
                && hasSizeContract(call.getScope().get())) {
            return Result.returned(FlowValue.number(0, FlowValue.MAX));
        }
        if (INDEX_CONSUMERS.contains(method)
                && !arguments.isEmpty()
                && call.getScope().isPresent()) {
            return Result.action(Action.CHECK_INDEX);
        }
        return Result.returned(FlowValue.unknown());
    }
}
