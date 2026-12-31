package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MapAccess;
import ru.akvine.zond.rules.support.MapNullChecks;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OptionalPresence;
import ru.akvine.zond.rules.support.optional.OptionalResults;
import ru.akvine.zond.rules.support.optional.OptionalTypes;

import java.util.Set;

/** Запасная операция оправдана на пути, где основное значение гарантированно отсутствует. */
public final class FallbackConditions {
    private static final Set<String> OPTIONALS = Set.of("Optional", "OptionalInt", "OptionalLong", "OptionalDouble");
    private static final Set<String> ADAPTERS = Set.of("map", "filter", "flatMap");

    private FallbackConditions() {
    }

    public static boolean possibleOptional(Expression source) {
        Expression receiver = Nodes.unwrap(source);
        String type = OptionalTypes.typeOf(receiver).orElse("");
        if (type.isEmpty()) {
            // В неполном classpath цепочка запроса иногда известна только до .optional() или findFirst().
            return receiver.isMethodCallExpr();
        }
        return OPTIONALS.contains(type) && LibraryTypes.compatible(receiver, type, "java.util." + type);
    }

    public static boolean empty(MethodCallExpr call, Expression receiver, OptionalPresence presence) {
        OptionalResults.Result value = new OptionalResults(presence).resolve(receiver, new CallFrame(call), 0);
        if (value.state() == OptionalResults.State.EMPTY) {
            return true;
        }
        Expression current = receiver;
        for (int step = 0; step < 8; step++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr operation)) {
                break;
            }
            if (operation.getNameAsString().equals("ofNullable") && operation.getArguments().size() == 1
                    && LibrarySymbols.on(operation, "java.util.Optional")) {
                return isNull(operation.getArgument(0));
            }
            if (!ADAPTERS.contains(operation.getNameAsString()) || operation.getScope().isEmpty()) {
                break;
            }
            current = Nodes.unwrap(operation.getScope().orElseThrow());
        }
        return false;
    }

    public static boolean guardedOptional(Node work, Expression receiver, OptionalPresence presence) {
        return Guards.guardedByBranch(work, (test, truth) -> {
            Expression checked = OptionalPresence.checked(test, !truth);
            // Если исходный Optional пуст, то пуст и результат map или filter. Обратное неверно.
            return checked != null && presence.requiredFor(receiver, checked);
        });
    }

    public static boolean isNull(Expression source) {
        Expression value = LocalTypes.initialExpression(source);
        for (int step = 0; step < 6 && value.isCastExpr(); step++) {
            value = LocalTypes.initialExpression(value.asCastExpr().getExpression());
        }
        return value.isNullLiteralExpr();
    }

    public static boolean guardedNull(Node work, MethodCallExpr call) {
        Expression source = Nodes.unwrap(call.getArgument(0));
        if (!source.isNameExpr() && !source.isFieldAccessExpr()) {
            return false;
        }
        return Guards.guardedByBranch(work, (test, truth) -> {
            Boolean outcome = MapNullChecks.whenNull(test, input -> new MapAccess(call).same(input, source));
            return outcome != null && outcome == truth;
        });
    }
}
