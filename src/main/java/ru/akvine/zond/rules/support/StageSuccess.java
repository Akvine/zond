package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.Type;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Для подтверждения сообщения важно, чтобы до него нельзя было дойти по пути ошибки. */
public final class StageSuccess {
    private static final Set<String> RECOVERY = Set.of("handle", "handleAsync", "exceptionally", "exceptionallyAsync",
            "exceptionallyCompose", "exceptionallyComposeAsync", "completeOnTimeout");

    private StageSuccess() {
    }

    public static boolean awaited(MethodCallExpr task, MethodCallExpr next) {
        MethodDeclaration method = Evidence.method(next).orElse(null);
        if (method == null) {
            return false;
        }
        LambdaExpr frame = next.findAncestor(LambdaExpr.class).orElse(null);
        if (checkedSuccess(task, next, method)) {
            return true;
        }
        return Evidence.inside(method)
                .filter(wait -> Evidence.named(wait, "get", "join") && wait.getScope().isPresent())
                .filter(wait -> Evidence.before(wait, next) && !Branches.guardedBeforeOnNormalPath(wait, next)
                        && wait.findAncestor(LambdaExpr.class).orElse(null) == frame
                        && !ConstantValues.isUnreachable(wait, method))
                .filter(wait -> requiresSuccess(wait.getScope().orElseThrow(), task))
                .anyMatch(wait -> !failureReaches(wait, next, method));
    }

    private static boolean checkedSuccess(MethodCallExpr task, MethodCallExpr next, MethodDeclaration method) {
        // Проверка ошибки до isDone оставляет окно, в котором результат может стать ошибочным.
        return Evidence.inside(method).filter(done -> Evidence.named(done, "isDone")
                        && done.getScope().filter(scope -> requiresSuccess(scope, task)).isPresent()
                        && Guards.guardedByBranch(next, (check, truth) -> truth && check == done))
                .anyMatch(done -> Guards.guardedByBranch(next, (check, truth) -> !truth
                        && check instanceof MethodCallExpr failed && Evidence.named(failed, "isCompletedExceptionally")
                        && Evidence.sameReceiver(done, failed) && Evidence.before(done, failed)));
    }

    public static boolean requiresSuccess(Expression value, MethodCallExpr task) {
        return depends(value, task, true, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
    }

    public static boolean related(Expression value, MethodCallExpr task) {
        return depends(value, task, false, Collections.newSetFromMap(new IdentityHashMap<>()), 0);
    }

    private static boolean depends(Expression value, MethodCallExpr task, boolean success, Set<Node> seen, int depth) {
        Expression stage = Nodes.unwrap(value);
        if (stage == task) {
            return true;
        }
        if (depth >= 16 || !seen.add(stage)) {
            return false;
        }
        if (!(stage instanceof MethodCallExpr call)) {
            return LocalTypes.stableLocal(stage).flatMap(VariableDeclarator::getInitializer)
                    .filter(initial -> depends(initial, task, success, seen, depth + 1)).isPresent();
        }
        if (Evidence.named(call, "allOf", "anyOf")
                && (!success || Evidence.named(call, "allOf") || call.getArguments().size() == 1)) {
            return call.getArguments().stream().anyMatch(arg -> depends(arg, task, success, seen, depth + 1));
        }
        String name = call.getNameAsString();
        StageTrigger trigger = StageTrigger.of(name);
        if (success && (trigger == StageTrigger.EITHER || RECOVERY.contains(name) && !rethrows(call))) {
            return false;
        }
        if (trigger == StageTrigger.START && !RECOVERY.contains(name)
                && !Evidence.named(call, "toCompletableFuture", "orTimeout", "copy", "minimalCompletionStage")) {
            return false;
        }
        return call.getScope().filter(scope -> depends(scope, task, success, seen, depth + 1)).isPresent()
                || (trigger == StageTrigger.BOTH || trigger == StageTrigger.EITHER) && !call.getArguments().isEmpty()
                && depends(call.getArgument(0), task, success, seen, depth + 1);
    }

    private static boolean rethrows(MethodCallExpr stage) {
        if (stage.getArguments().isEmpty() || !(stage.getArgument(0) instanceof LambdaExpr handler)) {
            return false;
        }
        if (handler.getBody().isBlockStmt()) {
            return handler.getBody().asBlockStmt().getStatements().getLast().filter(Statement::isThrowStmt).isPresent()
                    && handler.getBody().findAll(ReturnStmt.class).isEmpty();
        }
        return stage.getNameAsString().startsWith("exceptionallyCompose")
                && handler.getExpressionBody().orElse(null) instanceof MethodCallExpr failed
                && Evidence.named(failed, "failedFuture", "failedStage");
    }

    private static boolean failureReaches(MethodCallExpr wait, Node next, MethodDeclaration method) {
        Node node = wait.getParentNode().orElse(null);
        while (node != null && node != method) {
            if (node instanceof TryStmt attempt && Nodes.isInside(wait, attempt.getTryBlock())
                    && !Nodes.isInside(next, attempt.getTryBlock())) {
                if (attempt.getFinallyBlock().filter(block -> Nodes.isInside(next, block)).isPresent()
                        || attempt.getCatchClauses().stream().filter(handler -> catches(wait, handler))
                        .anyMatch(handler -> Nodes.isInside(next, handler) || !exits(handler.getBody()))) {
                    return true;
                }
            }
            node = node.getParentNode().orElse(null);
        }
        return false;
    }

    private static boolean catches(MethodCallExpr wait, CatchClause handler) {
        Type type = handler.getParameter().getType();
        if (type.isUnionType()) {
            return type.asUnionType().getElements().stream().anyMatch(element -> catches(wait, element));
        }
        return catches(wait, type);
    }

    private static boolean catches(MethodCallExpr wait, Type type) {
        return switch (LocalTypes.typeName(type)) {
            case "Throwable", "Exception", "RuntimeException", "CancellationException", "IllegalStateException" -> true;
            case "CompletionException" -> Evidence.named(wait, "join");
            case "InterruptedException", "ExecutionException" -> Evidence.named(wait, "get");
            case "TimeoutException" -> Evidence.named(wait, "get") && !wait.getArguments().isEmpty();
            default -> false;
        };
    }

    private static boolean exits(Statement statement) {
        if (statement.isBlockStmt()) {
            return statement.asBlockStmt().getStatements().getLast().filter(StageSuccess::exits).isPresent();
        }
        if (statement.isIfStmt()) {
            return exits(statement.asIfStmt().getThenStmt())
                    && statement.asIfStmt().getElseStmt().filter(StageSuccess::exits).isPresent();
        }
        return statement.isReturnStmt() || statement.isThrowStmt()
                || statement.isContinueStmt() || statement.isBreakStmt();
    }
}
