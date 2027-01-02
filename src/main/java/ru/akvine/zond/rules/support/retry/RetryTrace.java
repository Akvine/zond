package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;

/** Передача ошибки от места операции к политике повторов. Пустое имя означает неизвестный тип. */
public record RetryTrace(List<MethodCallExpr> callers) {
    public static final RetryTrace ROOT = new RetryTrace(List.of());

    public RetryTrace enter(MethodCallExpr caller) {
        List<MethodCallExpr> sites = new ArrayList<>(callers.size() + 1);
        sites.add(caller);
        sites.addAll(callers);
        return new RetryTrace(List.copyOf(sites));
    }

    public boolean repeats(MethodCallExpr site, RetryPolicy outer, MethodDeclaration target, RetryPolicy inner) {
        String failure = RetryFailures.directThrow(target);
        if (!failure.isEmpty() && !RetryFailures.of(inner).retries(failure)) {
            return false;
        }
        if (RetryRecovery.completes(target, inner, failure)) {
            return later(site);
        }
        return reaches(site, outer, failure);
    }

    public boolean reaches(MethodCallExpr site, RetryPolicy outer, String failure) {
        if (later(site)) {
            return true;
        }
        String outcome = through(site, failure);
        for (MethodCallExpr caller : callers) {
            if (later(caller)) {
                return true;
            }
            if (outcome != null) {
                outcome = through(caller, outcome);
            }
        }
        if (outcome == null) {
            return false;
        }
        RetryFailures filters = RetryFailures.of(outer);
        return outcome.equals("RestClientException") ? filters.transport() : filters.retries(outcome);
    }

    public static boolean later(MethodCallExpr call) {
        for (Node node = call; node != null && !(node instanceof MethodDeclaration); node = node.getParentNode().orElse(null)) {
            if (node instanceof Statement current && node.getParentNode().orElse(null) instanceof BlockStmt block) {
                boolean after = false;
                for (Statement next : block.getStatements()) {
                    if (next == current) {
                        after = true;
                    } else if (after && (next.findFirst(ThrowStmt.class).isPresent()
                            || next.findFirst(MethodCallExpr.class).isPresent()
                            || next.findFirst(ObjectCreationExpr.class).isPresent())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static String through(MethodCallExpr invocation, String failure) {
        String outcome = failure;
        for (Node node = invocation; node != null && !(node instanceof MethodDeclaration);
             node = node.getParentNode().orElse(null)) {
            if (!(node instanceof TryStmt attempt) || !Nodes.isInside(invocation, attempt.getTryBlock())) {
                continue;
            }
            if (outcome != null) {
                for (CatchClause handler : attempt.getCatchClauses()) {
                    if (accepts(handler, outcome)) {
                        outcome = handled(handler.getBody(), outcome, handler);
                        break;
                    }
                }
            }
            if (attempt.getFinallyBlock().isPresent()) {
                outcome = handled(attempt.getFinallyBlock().get(), outcome, null);
            }
        }
        return outcome;
    }

    public static boolean accepts(CatchClause handler, String failure) {
        Type type = handler.getParameter().getType();
        if (type.isUnionType()) {
            return type.asUnionType().getElements().stream()
                    .anyMatch(item -> accepts(handler, failure, LocalTypes.typeName(item)));
        }
        return accepts(handler, failure, LocalTypes.typeName(type));
    }

    public static boolean accepts(CatchClause handler, String failure, String caught) {
        return caught.equals("Throwable") || failure.isBlank() && caught.equals("Exception")
                || RetryFailures.hierarchy(handler, failure).contains(caught);
    }

    public static String handled(BlockStmt body, String original, CatchClause handler) {
        for (Statement statement : body.getStatements()) {
            if (statement instanceof ThrowStmt exit) {
                Expression value = Nodes.unwrap(exit.getExpression());
                if (handler != null && LocalTypes.aliasRoot(value).orElse(null) == handler.getParameter()) {
                    return original;
                }
                return RetryFailures.thrown(exit);
            }
            if (statement.isReturnStmt()) {
                return statement.asReturnStmt().getExpression().filter(expression ->
                        expression.findFirst(MethodCallExpr.class).isPresent()).isPresent() ? "" : null;
            }
            if (statement.findFirst(ThrowStmt.class, item -> !Nodes.isInNestedScope(item, body)).isPresent()) {
                return "";
            }
            if (statement.findFirst(MethodCallExpr.class, call -> !Nodes.isInNestedScope(call, body)
                    && !isLogging(call)).isPresent()) {
                return "";
            }
        }
        return handler == null ? original : null;
    }

    public static boolean isLogging(MethodCallExpr call) {
        return call.getScope().filter(Expression::isNameExpr)
                .map(scope -> scope.asNameExpr().getNameAsString()).filter(name ->
                        name.equalsIgnoreCase("log") || name.equalsIgnoreCase("logger")).isPresent();
    }
}
