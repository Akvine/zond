package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.EmptyPredicates;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

import static ru.akvine.zond.rules.flow.FlowObservations.IS_EMPTY_CALL;
import static ru.akvine.zond.rules.flow.FlowObservations.learnPresence;
import static ru.akvine.zond.rules.flow.FlowObservations.learnSize;

/** Чистые проверки не меняют аргументы и не стирают известное содержимое массива или коллекции. */
public final class FlowEmptiness {
    private static final Set<String> PRIMITIVE_OPTIONALS = Set.of("OptionalInt", "OptionalLong", "OptionalDouble");

    private FlowEmptiness() {
    }

    public static FlowValue evaluate(EmptyPredicates predicate, MethodCallExpr call,
                                     List<FlowValue> arguments, Sequence sequence) {
        if (!predicate.sizeTest()) {
            return testGroup(predicate, call, arguments);
        }
        FlowValue argument = arguments.getFirst();
        if (argument.isNull()) {
            return answer(predicate.positiveWhenEmpty());
        }
        if (!argument.isNotNull()) {
            return FlowValue.bool();
        }
        Boolean empty = empty(argument, sequence, Nodes.unwrap(call.getArgument(0)), predicate);
        if (empty == null) {
            return FlowValue.bool();
        }
        return answer(empty == predicate.positiveWhenEmpty());
    }

    private static Boolean empty(FlowValue argument, Sequence sequence, Expression expression, EmptyPredicates predicate) {
        if (argument.length() != FlowValue.NO_LENGTH) {
            return argument.length() == 0;
        }
        String text = SequenceOps.text(argument);
        if (text != null) {
            return text.isEmpty();
        }
        if (sequence != null && (sequence.collection() || sequence.kind() == Sequence.Kind.MAP)) {
            return sequence.values().isEmpty();
        }
        if (!predicate.objectTest()) {
            return null;
        }
        if (sequence != null && sequence.kind() == Sequence.Kind.PRIMITIVE_OPTIONAL
                || LibraryTypes.matches(expression, PRIMITIVE_OPTIONALS)) {
            return false;
        }
        if (sequence != null && sequence.kind() == Sequence.Kind.OPTIONAL) {
            return sequence.values().isEmpty();
        }
        return null;
    }

    // Вызов с одним массивом передаёт varargs целиком. Его нельзя считать одним элементом.
    private static FlowValue testGroup(EmptyPredicates predicate, MethodCallExpr call, List<FlowValue> values) {
        if (values.size() == 1 && (values.getFirst().length() != FlowValue.NO_LENGTH
                || call.getArgument(0).isNullLiteralExpr()
                || LocalTypes.typeOf(call.getArgument(0)).orElse("").endsWith("[]"))) {
            return FlowValue.bool();
        }
        boolean all = predicate == EmptyPredicates.ALL_EMPTY || predicate == EmptyPredicates.ALL_BLANK
                || predicate == EmptyPredicates.ALL_NULL || predicate == EmptyPredicates.ANY_NOT_NULL;
        boolean negate = predicate == EmptyPredicates.NONE_BLANK || predicate == EmptyPredicates.NONE_EMPTY
                || predicate == EmptyPredicates.ANY_NOT_NULL || predicate == EmptyPredicates.ALL_NOT_NULL;
        boolean unknown = false;
        for (FlowValue value : values) {
            Boolean matches = matches(predicate, value);
            if (matches == null) {
                unknown = true;
            } else if (matches != all) {
                return answer(all == negate);
            }
        }
        return unknown ? FlowValue.bool() : answer(all != negate);
    }

    private static Boolean matches(EmptyPredicates predicate, FlowValue value) {
        if (value.isNull()) {
            return true;
        }
        if (!value.isNotNull()) {
            return null;
        }
        String text = SequenceOps.text(value);
        return switch (predicate) {
            case ALL_EMPTY, ANY_EMPTY, NONE_EMPTY -> text == null ? null : text.isEmpty();
            case ALL_BLANK, ANY_BLANK, NONE_BLANK -> text == null ? null : text.isBlank();
            default -> false;
        };
    }

    private static FlowValue answer(boolean result) {
        return result ? FlowValue.number(1, 1) : FlowValue.number(0, 0);
    }

    public static void learn(MethodCallExpr call, EmptyPredicates predicate, FlowState whenTrue, FlowState whenFalse) {
        Expression argument = Nodes.unwrap(call.getArgument(0));
        String name = FlowInterpreter.key(argument, whenTrue);
        if (name == null) {
            return;
        }
        FlowState empty = predicate.positiveWhenEmpty() ? whenTrue : whenFalse;
        FlowState filled = predicate.positiveWhenEmpty() ? whenFalse : whenTrue;
        String reason = "проверено вызовом " + call.getNameAsString() + "()";
        boolean knownObject = empty.get(name).isNotNull();
        if (predicate.objectTest() && LibraryTypes.isType(argument, "java.util.Optional")) {
            learnPresence(name, true, reason, call, Set.of(name), filled);
            if (knownObject) {
                learnPresence(name, false, reason, call, Set.of(name), empty);
            }
        } else if (LinearSources.isCollection(argument) || LinearSources.isMap(argument)) {
            learnSize(name, FlowValue.number(1, FlowValue.MAX).withReason(reason, call), Set.of(name), filled);
            if (knownObject) {
                learnSize(name, FlowValue.number(0, 0).withReason(reason, call), Set.of(name), empty);
            }
        }
    }

    public static boolean emptyList(String name, FlowState state, Expression scope) {
        if (name == null || !state.hasFacts()) {
            return false;
        }
        FlowValue empty = state.fact(name + IS_EMPTY_CALL);
        return empty != null && empty.isConstant(1) && LinearSources.isList(scope);
    }
}
