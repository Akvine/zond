package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.TryStmt;

import java.util.ArrayList;
import java.util.List;

/** Успех ожидания не обязателен на пути через catch и при выполнении finally. */
public record TaskWaitRegion(BlockStmt required, List<BlockStmt> excluded) {
    public static final TaskWaitRegion ANY = new TaskWaitRegion(null, List.of());

    public boolean permits(Node read) {
        if (required != null && !Nodes.isInside(read, required)) {
            return false;
        }
        for (BlockStmt other : excluded) {
            if (Nodes.isInside(read, other)) {
                return false;
            }
        }
        return true;
    }

    public static TaskWaitRegion after(MethodCallExpr wait) {
        List<BlockStmt> excluded = new ArrayList<>();
        for (Node node = wait.getParentNode().orElse(null); node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr || node instanceof MethodDeclaration) {
                break;
            }
            if (node instanceof TryStmt attempt && Nodes.isInside(wait, attempt.getTryBlock())) {
                if (attempt.getCatchClauses().stream().anyMatch(handler -> !TaskSignals.exits(handler.getBody()))) {
                    return new TaskWaitRegion(attempt.getTryBlock(), List.copyOf(excluded));
                }
                attempt.getCatchClauses().forEach(handler -> excluded.add(handler.getBody()));
                attempt.getFinallyBlock().ifPresent(excluded::add);
            }
        }
        return excluded.isEmpty() ? ANY : new TaskWaitRegion(null, List.copyOf(excluded));
    }
}
