package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.web.ResponsePath;

import java.util.Set;

/** Формирование запроса не всегда запускает обмен. Повторы требуют, чтобы ошибка дошла до политики. */
public final class RetryCompletion {
    private static final Set<String> TRANSPORT = Set.of("RestClientException", "RuntimeException", "Exception", "Throwable");
    private static final Set<String> TERMINALS = Set.of("body", "toEntity", "toBodilessEntity", "toEntityList",
            "block", "blockOptional", "blockFirst", "blockLast");

    private RetryCompletion() {
    }

    public static boolean handled(MethodCallExpr invocation) {
        CatchClause clause = CodeContexts.catchingClause(invocation, TRANSPORT).orElse(null);
        if (clause == null || !(clause.getParentNode().orElse(null) instanceof TryStmt attempt)
                || Nodes.isInNestedScope(invocation, attempt) || attempt.getFinallyBlock().isPresent()
                || clause.getBody().findFirst(ThrowStmt.class).isPresent()) {
            return false;
        }
        if (clause.getBody().getStatements().getLast().filter(ReturnStmt.class::isInstance).isPresent()) {
            return true;
        }
        return attempt.getParentNode().orElse(null) instanceof BlockStmt block
                && block.getStatements().getLast().orElse(null) == attempt
                && block.getParentNode().orElse(null) instanceof MethodDeclaration;
    }

    public static boolean executed(MethodCallExpr retrieve, ResponsePath path, boolean reactiveRetry) {
        if (!retrieve.getNameAsString().equals("retrieve")) {
            return true;
        }
        Node top = Nodes.outerCall(retrieve);
        if (consumed(retrieve, reactiveRetry)) {
            return true;
        }
        if (!(top.getParentNode().orElse(null) instanceof VariableDeclarator variable)) {
            return false;
        }
        MethodDeclaration owner = retrieve.findAncestor(MethodDeclaration.class).orElse(null);
        if (owner == null) {
            return false;
        }
        for (MethodCallExpr action : owner.findAll(MethodCallExpr.class)) {
            if (action.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == variable
                    && Evidence.before(top, action) && path.reachable(action, owner)
                    && consumed(action, reactiveRetry) && !handled(action)) {
                return true;
            }
        }
        return false;
    }

    private static boolean consumed(MethodCallExpr site, boolean reactiveRetry) {
        Node node = site;
        while (node instanceof MethodCallExpr current) {
            if (TERMINALS.contains(current.getNameAsString()) || reactiveRetry
                    && Evidence.named(current, "bodyToMono", "bodyToFlux", "toEntityFlux")) {
                return true;
            }
            Node parent = current.getParentNode().orElse(null);
            if (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != current) {
                break;
            }
            node = parent;
        }
        return false;
    }
}
