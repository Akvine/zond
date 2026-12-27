package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

import java.util.List;

/** В стандартных supplyAsync/runAsync аргумент cancel(true) не прерывает исполняющийся код. */
public final class CompletableCancellation {
    private CompletableCancellation() {
    }

    public static void inspect(Review scan) {
        scan.calls("cancel").filter(call -> call.getScope().isPresent() && call.getArguments().size() == 1
                        && ConstantValues.condition(call.getArgument(0)).orElse(false))
                .forEach(cancel -> check(scan, cancel, cancel.getScope().get(), 0));
        FutureRace.inspect(scan, (race, wait, cancel, member) -> {
            MethodCallExpr started = FutureTasks.started(member);
            if (FutureTasks.completable(started) && ConstantValues.condition(cancel.getArgument(0)).orElse(false)) {
                report(scan, cancel, started);
            }
        });
    }

    private static void check(Review scan, MethodCallExpr cancel, Expression task, int depth) {
        Node scope = Nodes.enclosingCallable(cancel).orElse(null);
        if (scope == null || ConstantValues.isUnreachable(cancel, scope)) {
            return;
        }
        MethodCallExpr started = FutureTasks.started(task);
        if (FutureTasks.completable(started)) {
            if (timeout(cancel, task)) {
                report(scan, cancel, started);
            }
            return;
        }
        if (depth >= 3 || !(scope instanceof MethodDeclaration method)
                || !(LocalTypes.aliasRoot(task).orElse(null) instanceof Parameter parameter)) {
            return;
        }
        int index = method.getParameters().indexOf(parameter);
        if (index < 0) {
            return;
        }
        for (CallGraph.Call entry : scan.graph().callsTo(method)) {
            MethodCallExpr site = entry.site();
            if (site.getArguments().size() > index && entry.caller() != method
                    && scan.graph().targetsOf(site).size() == 1) {
                check(scan, site, site.getArgument(index), depth + 1);
            }
        }
    }

    private static void report(Review scan, MethodCallExpr cancel, MethodCallExpr started) {
        String detail = "Задача создана через " + started.getNameAsString()
                + "(). Если она уже работает, cancel(true) меняет состояние результата без прерывания потока. "
                + "Задайте срок самой операции или используйте поддерживаемый ею сигнал остановки";
        if (scan.explainPaths()) {
            scan.report(cancel, detail, List.of(
                    scan.step(started, "Запуск фоновой задачи", 1),
                    scan.step(cancel, "Отмена результата из вызывающего потока", 0)));
        } else {
            scan.reportAt(cancel, detail);
        }
    }

    private static boolean timeout(MethodCallExpr cancel, Expression task) {
        TryStmt block = cancel.findAncestor(TryStmt.class).orElse(null);
        if (block == null || Nodes.isInNestedScope(cancel, block) || Nodes.isInside(cancel, block.getTryBlock())) {
            return false;
        }
        if (block.getCatchClauses().stream().noneMatch(handler -> handler.getParameter().getTypeAsString()
                .contains("TimeoutException") && Nodes.isInside(cancel, handler))
                && block.getFinallyBlock().filter(handler -> Nodes.isInside(cancel, handler)).isEmpty()) {
            return false;
        }
        return block.getTryBlock().findFirst(MethodCallExpr.class, wait -> Evidence.named(wait, "get")
                && wait.getArguments().size() == 2 && !Nodes.isInNestedScope(wait, block)
                && wait.getScope().filter(scope -> FutureTasks.same(scope, task)).isPresent()).isPresent();
    }
}
