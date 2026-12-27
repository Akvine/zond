package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Мутации локального построителя до чтения ответа. Условное изменение оставляет состояние неизвестным. */
public record ResponseChanges(List<MethodCallExpr> calls, boolean uncertain) {
    private static final Set<String> OBSERVERS = Set.of("get", "getFirst", "build", "getStatus",
            "getContentType", "getStatusCode", "getHeaders", "getBody", "getAllow", "getLocation", "getContentLength");

    public static ResponseChanges before(NameExpr reference, ResponsePath path) {
        VariableDeclarator local = LocalTypes.aliasRoot(reference).filter(VariableDeclarator.class::isInstance)
                .map(VariableDeclarator.class::cast).orElse(null);
        MethodDeclaration owner = reference.findAncestor(MethodDeclaration.class).orElse(null);
        if (local == null || owner == null || reference.getBegin().isEmpty()) {
            return new ResponseChanges(List.of(), true);
        }
        List<MethodCallExpr> calls = new ArrayList<>();
        boolean uncertain = false;
        for (NameExpr use : owner.findAll(NameExpr.class)) {
            if (use == reference || use.getBegin().filter(at -> at.isBefore(reference.getBegin().orElseThrow())).isEmpty()
                    || LocalTypes.aliasRoot(use).orElse(null) != local || !path.reachable(use, owner)) {
                continue;
            }
            if (use.getParentNode().orElse(null) instanceof VariableDeclarator) {
                continue;
            }
            Expression current = use;
            while (current.getParentNode().orElse(null) instanceof MethodCallExpr fluent
                    && fluent.getScope().orElse(null) == current) {
                current = fluent;
            }
            if (!(current instanceof MethodCallExpr call)) {
                uncertain = true;
                continue;
            }
            if (OBSERVERS.contains(call.getNameAsString()) && call.getScope().orElse(null) == use) {
                continue;
            }
            if (call.getParentNode().orElse(null) instanceof ExpressionStmt
                    && !Nodes.isInNestedScope(use, owner) && Nodes.enclosingLoop(use).isEmpty()) {
                calls.add(call);
            } else {
                uncertain = true;
            }
        }
        return new ResponseChanges(List.copyOf(calls), uncertain);
    }
}
