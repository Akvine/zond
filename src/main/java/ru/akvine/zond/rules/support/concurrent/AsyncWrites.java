package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.HttpCalls;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Messaging;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.List;

/** Сопоставляет эффект, его получателя и параметры. Две операции чтения не считаются повторной записью. */
public final class AsyncWrites {
    private AsyncWrites() {
    }

    public static boolean writes(MethodCallExpr operation) {
        if (Evidence.writes(operation) || Messaging.describeSend(operation).isPresent()) {
            return true;
        }
        String method = operation.getNameAsString();
        if (!method.startsWith("post") && !method.startsWith("patch") && !method.equals("exchange")) {
            return false;
        }
        if (HttpCalls.describeKnownClient(operation).isEmpty()) {
            return false;
        }
        if (!method.equals("exchange")) {
            return true;
        }
        if (operation.getArguments().size() < 2) {
            return false;
        }
        String verb = operation.getArgument(1).toString();
        return verb.equals("POST") || verb.equals("PATCH") || verb.endsWith(".POST") || verb.endsWith(".PATCH");
    }

    public static List<MethodCallExpr> effects(MethodCallExpr task) {
        if (task == null || task.getArguments().isEmpty()) {
            return List.of();
        }
        Expression work = LocalTypes.initialExpression(task.getArgument(0));
        if (!(work instanceof LambdaExpr lambda)) {
            return List.of();
        }
        return lambda.getBody().findAll(MethodCallExpr.class, operation -> !Nodes.isInNestedScope(operation, lambda)
                && !ConstantValues.isUnreachable(operation, lambda) && writes(operation));
    }

    public static boolean same(MethodCallExpr first, MethodCallExpr second) {
        if (!first.getNameAsString().equals(second.getNameAsString()) || first.getScope().isEmpty()
                || second.getScope().isEmpty() || first.getArguments().size() != second.getArguments().size()
                || !sameValue(first.getScope().get(), second.getScope().get())) {
            return false;
        }
        for (int i = 0; i < first.getArguments().size(); i++) {
            if (!sameValue(first.getArgument(i), second.getArgument(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameValue(Expression first, Expression second) {
        Expression left = Nodes.unwrap(first);
        Expression right = Nodes.unwrap(second);
        Node declaration = LocalTypes.aliasRoot(left).orElse(null);
        if (declaration != null) {
            if (declaration == LocalTypes.aliasRoot(right).orElse(null)) {
                return !ConstantValues.isReassigned(declaration);
            }
            Object value = ConstantValues.evaluate(left).orElse(null);
            return value != null && ConstantValues.evaluate(right).filter(value::equals).isPresent();
        }
        if (left.isObjectCreationExpr() || left.isMethodCallExpr() || left.isAssignExpr() || left.isUnaryExpr()) {
            return false;
        }
        return Evidence.same(left, right);
    }

    public static void inspectTimeout(Review scan) {
        scan.calls("get").filter(wait -> wait.getArguments().size() == 2 && wait.getScope().isPresent())
                .forEach(wait -> timeout(scan, wait, wait.getScope().get()));
    }

    private static void timeout(Review scan, MethodCallExpr wait, Expression task) {
        TryStmt block = wait.findAncestor(TryStmt.class).orElse(null);
        if (block == null || !Nodes.isInside(wait, block.getTryBlock()) || Nodes.isInNestedScope(wait, block)
                || ConstantValues.isUnreachable(wait, block) || FutureTasks.noWork(task, wait)) {
            return;
        }
        MethodCallExpr launch = FutureTasks.started(task);
        List<MethodCallExpr> operations = effects(launch);
        if (operations.isEmpty()) {
            return;
        }
        for (CatchClause handler : block.getCatchClauses()) {
            if (!handler.getParameter().getTypeAsString().contains("TimeoutException")) {
                continue;
            }
            for (MethodCallExpr effect : operations) {
                MethodCallExpr repeated = handler.getBody().findFirst(MethodCallExpr.class, candidate ->
                        !Nodes.isInNestedScope(candidate, handler) && !ConstantValues.isUnreachable(candidate, handler)
                                && same(effect, candidate)).orElse(null);
                if (repeated != null) {
                    report(scan, wait, effect, repeated);
                    return;
                }
            }
        }
    }

    private static void report(Review scan, MethodCallExpr wait, MethodCallExpr effect, MethodCallExpr repeated) {
        String detail = "После TimeoutException повторяется " + effect.getNameAsString()
                + " с теми же аргументами. Отмена задачи не откатывает уже выполненную запись";
        if (scan.explainPaths()) {
            scan.report(wait, detail, List.of(
                    scan.step(effect, "Запись в фоновой задаче", 1),
                    scan.step(wait, "Истёк срок ожидания ответа", 0),
                    scan.step(repeated, "Повтор той же операции", 0)));
        } else {
            scan.reportAt(wait, detail);
        }
    }
}
