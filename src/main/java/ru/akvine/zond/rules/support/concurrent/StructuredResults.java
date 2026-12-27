package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.List;

/** Контракт первой версии preview StructuredTaskScope.ShutdownOnFailure (JDK 21–24). */
public final class StructuredResults {
    private static final String JDK_SCOPE = "java.util.concurrent.StructuredTaskScope";

    private StructuredResults() {
    }

    public static void inspect(Review scan) {
        scan.calls("fork").filter(fork -> fork.getScope().isPresent() && !TestClasses.isInside(fork))
                .forEach(fork -> Evidence.method(fork).filter(method -> !ConstantValues.isUnreachable(fork, method))
                        .ifPresent(method -> inspect(scan, fork, method)));
    }

    private static void inspect(Review scan, MethodCallExpr fork, MethodDeclaration method) {
        ValueOrigins values = new ValueOrigins(method);
        Expression scope = values.source(fork.getScope().orElseThrow());
        if (!(scope instanceof ObjectCreationExpr creation) || !shutdownOnFailure(creation)) {
            return;
        }
        TaskState group = new TaskState(scope, values);
        TaskState task = new TaskState(fork, values);
        List<MethodCallExpr> calls = Evidence.inside(method)
                .filter(call -> !Nodes.isInNestedScope(call, method) && !ConstantValues.isUnreachable(call, method))
                .toList();
        for (MethodCallExpr get : calls) {
            if (!Evidence.named(get, "get") || !get.getArguments().isEmpty() || !task.matches(get)
                    || !Evidence.before(fork, get) || TaskState.handled(get) || task.proven(get, "SUCCESS")) {
                continue;
            }
            boolean joined = calls.stream().anyMatch(join -> joins(join, group) && Evidence.between(fork, join, get)
                    && !Branches.guardedBeforeOnNormalPath(join, get));
            if (joined && !handlesFailure(fork, get, calls, group, task)) {
                scan.report(get, "join() в ShutdownOnFailure не передаёт ошибку задачи. После join вызовите "
                        + "throwIfFailed() или убедитесь в состоянии SUCCESS перед get()");
            }
        }
    }

    private static boolean shutdownOnFailure(ObjectCreationExpr creation) {
        String type = creation.getType().getNameWithScope();
        if (!type.equals("StructuredTaskScope.ShutdownOnFailure") && !type.equals("ShutdownOnFailure")
                && !type.equals(JDK_SCOPE + ".ShutdownOnFailure")) {
            return false;
        }
        return creation.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .noneMatch(item -> item.getNameAsString().endsWith(".StructuredTaskScope")
                        && !item.getNameAsString().equals(JDK_SCOPE)
                        || item.getNameAsString().endsWith(".ShutdownOnFailure")
                        && !item.getNameAsString().equals(JDK_SCOPE + ".ShutdownOnFailure"))
                && ProjectDeclarations.of(creation).find("StructuredTaskScope", creation).isEmpty()
                && ProjectDeclarations.of(creation).find("ShutdownOnFailure", creation).isEmpty();
    }

    private static boolean joins(MethodCallExpr join, TaskState group) {
        return Evidence.named(join, "join", "joinUntil") && group.matches(join);
    }

    private static boolean handlesFailure(MethodCallExpr fork, MethodCallExpr get, List<MethodCallExpr> calls,
                                          TaskState group, TaskState task) {
        if (calls.stream().anyMatch(check -> Evidence.named(check, "throwIfFailed")
                && Evidence.between(fork, check, get) && !Branches.isConditionalBefore(check, get)
                && (group.matches(check) || check.getScope().filter(scope -> scope instanceof MethodCallExpr join
                && joins(join, group)).isPresent()))) {
            return true;
        }
        if (Guards.guardedByBranch(get, (guard, truth) -> guard instanceof MethodCallExpr status
                && (truth ? Evidence.named(status, "isEmpty") : Evidence.named(status, "isPresent"))
                && status.getScope().filter(scope -> scope instanceof MethodCallExpr exception
                && Evidence.named(exception, "exception") && group.matches(exception)).isPresent())) {
            return true;
        }
        // С единственной задачей и без явной отмены исключение состояния FAILED оставляет SUCCESS.
        return task.excludes(get, "FAILED") && calls.stream().noneMatch(other -> other != fork
                && Evidence.named(other, "fork", "shutdown") && group.matches(other) && Evidence.before(other, get));
    }
}
