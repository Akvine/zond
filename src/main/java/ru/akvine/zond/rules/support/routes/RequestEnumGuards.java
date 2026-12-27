package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Optional;

/** Проверка должна ограничивать именно строку, которую затем передают в valueOf. */
public final class RequestEnumGuards {
    private RequestEnumGuards() {
    }

    public static boolean checked(MethodCallExpr parse, Expression raw) {
        if (!parse.getNameAsString().equals("valueOf")) {
            return false;
        }
        Optional<String> type = parse.getArguments().size() == 1
                ? parse.getScope().map(MethodCalls::receiverName)
                : parse.getArgument(0).toClassExpr().map(token -> LocalTypes.typeName(token.getType()));
        return type.isPresent() && Guards.guardedByBranch(parse, (expression, truth) ->
                valid(expression, truth, type.get(), Nodes.unwrap(raw)) && unchanged(raw, expression, parse));
    }

    private static boolean valid(Expression test, boolean truth, String type, Expression text) {
        if (test instanceof BinaryExpr relation && (relation.getOperator() == BinaryExpr.Operator.NOT_EQUALS
                || relation.getOperator() == BinaryExpr.Operator.EQUALS)) {
            boolean nonNull = truth == (relation.getOperator() == BinaryExpr.Operator.NOT_EQUALS);
            Expression candidate = relation.getLeft().isNullLiteralExpr() ? relation.getRight() : relation.getLeft();
            return nonNull && (relation.getLeft().isNullLiteralExpr() || relation.getRight().isNullLiteralExpr())
                    && candidate instanceof MethodCallExpr call && call.getNameAsString().equals("getEnum")
                    && sameArguments(call, type, text);
        }
        if (!(test instanceof MethodCallExpr call)) {
            return false;
        }
        if (call.getNameAsString().equals("isValidEnum")) {
            return truth && sameArguments(call, type, text);
        }
        String terminal = call.getNameAsString();
        if (!(truth ? terminal.equals("anyMatch") : terminal.equals("noneMatch"))
                || call.getArguments().size() != 1 || call.getScope().isEmpty()) {
            return false;
        }
        boolean sameEnum = call.getScope().get().findAll(MethodCallExpr.class).stream()
                .anyMatch(source -> source.getNameAsString().equals("values")
                        && source.getScope().map(MethodCalls::receiverName).filter(type::equals).isPresent());
        return sameEnum && call.getArgument(0).findAll(MethodCallExpr.class).stream()
                .anyMatch(equals -> equals.getNameAsString().equals("equals") && equals.getArguments().size() == 1
                        && equals.getScope().filter(left -> sameName(left, equals.getArgument(0), text)
                        || sameName(equals.getArgument(0), left, text)).isPresent());
    }

    private static boolean sameName(Expression candidate, Expression other, Expression text) {
        return Nodes.unwrap(candidate).equals(text) && Nodes.unwrap(other) instanceof MethodCallExpr call
                && "name".equals(call.getNameAsString()) && call.getArguments().isEmpty();
    }

    private static boolean sameArguments(MethodCallExpr call, String type, Expression text) {
        return call.getArguments().size() == 2 && call.getArgument(0).toClassExpr()
                .map(token -> LocalTypes.typeName(token.getType())).filter(type::equals).isPresent()
                && Nodes.unwrap(call.getArgument(1)).equals(text);
    }

    private static boolean unchanged(Expression raw, Expression guard, MethodCallExpr parse) {
        return Nodes.enclosingCallable(parse).stream().flatMap(owner -> owner.findAll(AssignExpr.class).stream())
                .noneMatch(write -> write.getTarget().equals(raw) && write.getBegin().isPresent()
                        && guard.getEnd().filter(end -> end.isBefore(write.getBegin().get())).isPresent()
                        && parse.getBegin().filter(start -> start.isAfter(write.getBegin().get())).isPresent());
    }
}
