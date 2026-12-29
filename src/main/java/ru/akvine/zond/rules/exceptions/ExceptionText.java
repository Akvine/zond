package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.FormattedValues;
import ru.akvine.zond.rules.support.LogBindings;
import ru.akvine.zond.rules.support.MethodCalls;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Отслеживает сам текст ошибки, не перенося его на длину, булевы проверки и невыводимые параметры. */
public final class ExceptionText {
    private static final Set<String> TEXT = Set.of("getMessage", "getLocalizedMessage", "toString");
    private static final Set<String> PRESERVING = Set.of("trim", "strip", "toUpperCase", "toLowerCase",
            "stripLeading", "stripTrailing", "concat");

    private ExceptionText() {
    }

    public static boolean carries(Expression value, Predicate<Expression> tracked) {
        if (value instanceof BinaryExpr binary) {
            return binary.getOperator() == BinaryExpr.Operator.PLUS
                    && (tracked.test(binary.getLeft()) || tracked.test(binary.getRight()));
        }
        if (value.isMethodReferenceExpr() && TEXT.contains(value.asMethodReferenceExpr().getIdentifier())) {
            return tracked.test(value.asMethodReferenceExpr().getScope());
        }
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        String method = call.getNameAsString();
        if (TEXT.contains(method) && call.getArguments().isEmpty() || PRESERVING.contains(method)) {
            return call.getScope().filter(tracked).isPresent()
                    || method.equals("concat") && call.getArguments().stream().anyMatch(tracked);
        }
        if (call.getArguments().size() == 1 && (method.equals("valueOf") && MethodCalls.isStaticCallOn(call, "java.lang.String")
                || method.equals("toString") && MethodCalls.isStaticCallOn(call, "java.util.Objects"))) {
            return tracked.test(call.getArgument(0));
        }
        Optional<List<LogBindings.Field>> formatted = FormattedValues.string(call);
        return formatted.isPresent() && formatted.get().stream().map(LogBindings.Field::value).anyMatch(tracked);
    }
}
