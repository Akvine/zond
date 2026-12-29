package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.text.StringBranches;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Возможные возвращаемые выражения. Вычисление аргумента orElse само по себе не означает выбор его значения. */
public record FallbackSelection(Expression primary, Expression alternative) {
    private static final Set<String> OPTIONAL = Set.of("orElse", "orElseGet");
    private static final Set<String> OBJECTS = Set.of("requireNonNullElse", "requireNonNullElseGet");

    public static Optional<FallbackSelection> of(MethodCallExpr method, OptionalPresence presence) {
        String name = method.getNameAsString();
        if (OPTIONAL.contains(name) && method.getArguments().size() == 1 && method.getScope().isPresent()) {
            Expression receiver = LocalTypes.initialExpression(method.getScope().get());
            Expression fallback = fallback(method);
            if (receiver instanceof MethodCallExpr origin && LibrarySymbols.on(origin, "java.util.Optional")) {
                if (origin.getNameAsString().equals("empty") && origin.getArguments().isEmpty()) {
                    return Optional.of(new FallbackSelection(null, fallback));
                }
                if (origin.getArguments().size() == 1) {
                    Expression first = Nodes.unwrap(origin.getArgument(0));
                    if (origin.getNameAsString().equals("of")) {
                        return Optional.of(new FallbackSelection(first, null));
                    }
                    if (origin.getNameAsString().equals("ofNullable")) {
                        return Optional.of(nullable(first, fallback));
                    }
                }
            }
            if (presence.alwaysPresent(receiver)) {
                return Optional.of(new FallbackSelection(receiver, null));
            }
            if (receiver instanceof MethodCallExpr call && call.getNameAsString().equals("filter")
                    && call.getScope().isPresent() && call.getArguments().size() == 1
                    && call.getArgument(0).isLambdaExpr()) {
                Expression filter = call.getArgument(0).asLambdaExpr().getExpressionBody().map(Nodes::unwrap).orElse(null);
                if (filter != null && filter.isBooleanLiteralExpr() && !filter.asBooleanLiteralExpr().getValue()) {
                    return Optional.of(new FallbackSelection(null, fallback));
                }
            }
            if (LocalTypes.typeOf(receiver).filter(type -> type.equals("Optional")).isPresent()
                    || receiver instanceof MethodCallExpr call && call.getNameAsString().equals("filter")
                    && call.getScope().filter(presence::alwaysPresent).isPresent()) {
                return Optional.of(new FallbackSelection(receiver, fallback));
            }
        }
        if (OBJECTS.contains(name) && method.getArguments().size() == 2 && LibrarySymbols.on(method, "java.util.Objects")) {
            return Optional.of(nullable(method.getArgument(0), fallback(method)));
        }
        return Optional.empty();
    }

    public static FallbackSelection nullable(Expression first, Expression fallback) {
        Expression value = LocalTypes.initialExpression(first);
        if (value.isNullLiteralExpr()) {
            return new FallbackSelection(null, fallback);
        }
        boolean required = OptionalPresence.notNull(value)
                || first.isNameExpr() && Guards.guardedByBranch(first,
                (test, truth) -> StringBranches.nullTest(test, truth, first, false));
        return new FallbackSelection(first, required ? null : fallback);
    }

    public static Expression fallback(MethodCallExpr method) {
        Expression argument = Nodes.unwrap(method.getArgument(method.getArguments().size() - 1));
        if (method.getNameAsString().endsWith("Get")) {
            return argument.isLambdaExpr() ? argument.asLambdaExpr().getExpressionBody().orElse(null) : null;
        }
        return argument;
    }

    public List<Expression> choices() {
        List<Expression> choices = new ArrayList<>(2);
        if (primary != null) {
            choices.add(primary);
        }
        if (alternative != null) {
            choices.add(alternative);
        }
        return choices;
    }
}
