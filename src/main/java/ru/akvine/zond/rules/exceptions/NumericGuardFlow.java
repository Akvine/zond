package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;

/** Отличает обработчик с обязательным отказом от логирования ошибки и продолжения работы. */
public final class NumericGuardFlow {
    private final Set<String> references = new HashSet<>();

    public NumericGuardFlow(List<SourceFile> files) {
        for (SourceFile file : files) {
            for (MethodReferenceExpr reference : file.nodesOf(MethodReferenceExpr.class)) {
                references.add(reference.getIdentifier());
            }
        }
    }

    public boolean callersKnown(MethodDeclaration method) {
        return !references.contains(method.getNameAsString()) && !method.isAnnotationPresent("Override")
                && !method.isAnnotationPresent("Async") && !CodeContexts.isCalledByFramework(method);
    }

    public static boolean rejects(CatchClause handler) {
        BlockStmt block = handler.getBody();
        if (block.isEmpty() || !block.getStatement(block.getStatements().size() - 1).isThrowStmt()
                || block.findFirst(ReturnStmt.class, statement -> !Nodes.isInNestedScope(statement, block)).isPresent()
                || interrupted(block)) {
            return false;
        }
        return handler.getParentNode().orElse(null) instanceof TryStmt attempt
                && attempt.getCatchClauses().size() == 1 && attempt.getFinallyBlock().isEmpty();
    }

    public static boolean required(MethodCallExpr site, MethodDeclaration method, boolean direct) {
        Node event = event(site, direct);
        if (event == null || method.getBody().isEmpty() || method.isAnnotationPresent("Async")
                || Branches.isConditionalWithin(event, method)) {
            return false;
        }
        return method.getBody().get().findFirst(ReturnStmt.class, exit ->
                exit.getEnd().flatMap(end -> site.getBegin().map(end::isBefore)).orElse(true)
                && !Nodes.isInNestedScope(exit, method) && !Nodes.isInside(site, exit)).isEmpty();
    }

    public static boolean precedes(MethodCallExpr check, MethodCallExpr use, boolean direct) {
        Node event = event(check, direct);
        return event != null && !Nodes.isInside(use, event) && Evidence.before(event, use)
                && Nodes.enclosingCallable(event).orElse(null) == Nodes.enclosingCallable(use).orElse(null)
                && !Branches.isConditionalBefore(event, use)
                && Nodes.enclosingLoop(use).isEmpty() && !CodeContexts.isDeferred(use);
    }

    private static boolean interrupted(BlockStmt block) {
        return block.findFirst(BreakStmt.class).isPresent() || block.findFirst(ContinueStmt.class).isPresent();
    }

    private static Node event(MethodCallExpr site, boolean direct) {
        if (!direct) {
            return site;
        }
        for (Node node = site; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof TryStmt attempt) {
                BlockStmt body = attempt.getTryBlock();
                return Nodes.isInside(site, body) && !interrupted(body)
                        && !Branches.isConditionalWithin(site, body) ? attempt : null;
            }
        }
        return null;
    }
}
