package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TaskInterleavings;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Выявляет гонку, где отказ участника превращается в обычный null и отменяет оставшиеся запросы. */
public final class NullRaceWinner {
    private NullRaceWinner() {
    }

    public static void inspect(Review scan) {
        Set<MethodCallExpr> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        FutureRace.inspect(scan, (race, wait, cancel, member) -> {
            if (reported.contains(race.group()) || !unvalidated(wait, cancel)) {
                return;
            }
            MethodCallExpr source = race.members().stream().map(LocalTypes::initialExpression)
                    .filter(MethodCallExpr.class::isInstance).map(MethodCallExpr.class::cast)
                    .filter(NullRaceWinner::returnsNullOnFailure).findFirst().orElse(null);
            if (source == null) {
                return;
            }
            reported.add(race.group());
            String detail = "anyOf выбирает первое завершение, в том числе null после ошибки. "
                    + "Проверьте результат перед отменой остальных задач или дождитесь первого успешного ответа";
            if (scan.explainPaths()) {
                scan.report(race.group(), detail, List.of(
                        scan.step(source, "Ошибка задачи превращается в null", 1),
                        scan.step(wait, "Получен первый результат", 0),
                        scan.step(cancel, "Отмена участника до проверки результата", 0)));
            } else {
                scan.reportAt(race.group(), detail);
            }
        });
    }

    private static boolean unvalidated(MethodCallExpr wait, MethodCallExpr cancel) {
        Node node = wait;
        while (node.getParentNode().orElse(null) instanceof CastExpr
                || node.getParentNode().orElse(null) instanceof EnclosedExpr) {
            node = node.getParentNode().orElseThrow();
        }
        if (!(node.getParentNode().orElse(null) instanceof VariableDeclarator result)
                || result.getInitializer().orElse(null) != node || ConstantValues.isReassigned(result)) {
            return false;
        }
        String name = result.getNameAsString();
        Node point = cancel;
        LambdaExpr callback = cancel.findAncestor(LambdaExpr.class).orElse(null);
        if (callback != null && !Nodes.isInside(wait, callback)
                && callback.getParentNode().orElse(null) instanceof MethodCallExpr operation) {
            if (!Evidence.named(operation, "forEach", "forEachOrdered")) {
                return false;
            }
            point = operation;
        }
        if (Guards.isProven(point, (expression, truth) -> Guards.isNullCheck(expression, name),
                check -> Evidence.named(check, "requireNonNull", "notNull", "checkNotNull")
                        && !check.getArguments().isEmpty() && references(check.getArgument(0), result))) {
            return false;
        }
        Node scope = Nodes.enclosingCallable(wait).orElse(null);
        if (scope == null) {
            return false;
        }
        // Передача результата другому обработчику или собственная замена null снимают доказательство.
        return scope.findFirst(NameExpr.class, usage -> usage.getNameAsString().equals(name)
                && Evidence.before(wait, usage) && Evidence.before(usage, cancel)
                && references(usage, result)).isEmpty();
    }

    private static boolean references(Expression usage, VariableDeclarator result) {
        return LocalTypes.aliasRoot(usage).orElse(null) == result;
    }

    private static boolean returnsNullOnFailure(MethodCallExpr source) {
        if (source.getArguments().isEmpty() || !(Nodes.unwrap(source.getArgument(0)) instanceof LambdaExpr lambda)) {
            return false;
        }
        if (Evidence.named(source, "supplyAsync") && FutureInputs.factory(source)) {
            return lambda.findFirst(CatchClause.class, handler -> !Nodes.isInNestedScope(handler, lambda)
                    && handler.getBody().findFirst(ReturnStmt.class, statement ->
                    statement.getExpression().map(Nodes::unwrap).filter(Expression::isNullLiteralExpr).isPresent()
                            && !Nodes.isInNestedScope(statement, handler)
                            && !ConstantValues.isUnreachable(statement, lambda)).isPresent()).isPresent();
        }
        Expression value = TaskInterleavings.composedStage(lambda).map(Nodes::unwrap).orElse(null);
        if (value == null) {
            return false;
        }
        if (Evidence.named(source, "exceptionally", "exceptionallyAsync")) {
            return value.isNullLiteralExpr();
        }
        if (!Evidence.named(source, "handle", "handleAsync") || lambda.getParameters().size() != 2) {
            return false;
        }
        if (value.isNullLiteralExpr()) {
            return true;
        }
        if (!(value instanceof ConditionalExpr selection) || !(selection.getCondition() instanceof BinaryExpr test)
                || !Guards.isNullCheck(test, lambda.getParameter(1).getNameAsString())) {
            return false;
        }
        Expression failure = test.getOperator() == BinaryExpr.Operator.NOT_EQUALS
                ? selection.getThenExpr() : selection.getElseExpr();
        return Nodes.unwrap(failure).isNullLiteralExpr();
    }
}
