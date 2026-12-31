package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.IdentityHashMap;
import java.util.Map;

/** Страница, отброшенная до чтения или заменённая через first()/withPage(...), не сдвигает результат. */
public final class PageDemand {
    private static final int MAX_ALIASES = 10;
    private final Map<Node, LocalDefinitions> definitions = new IdentityHashMap<>();

    public boolean used(Expression page, int depth) {
        if (depth >= MAX_ALIASES) {
            return true;
        }
        Node parent = ValueOrigins.parent(page);
        if (parent instanceof ExpressionStmt) {
            return false;
        }
        if (parent instanceof MethodCallExpr call && call.getScope().map(Nodes::unwrap).orElse(null) == page) {
            return switch (call.getNameAsString()) {
                case "first", "withPage", "getPageSize", "getSort", "getSortOr", "isPaged", "isUnpaged" -> false;
                case "withSort", "next", "previousOrFirst" -> used(call, depth + 1);
                default -> true;
            };
        }
        if (parent instanceof VariableDeclarator local && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
            Node scope = Nodes.localBindingScope(local).orElse(null);
            if (scope != null) {
                return scope.findFirst(NameExpr.class, use -> reaches(local, use, scope) && used(use, depth + 1)).isPresent();
            }
        }
        return true;
    }

    public boolean reaches(VariableDeclarator local, NameExpr use, Node scope) {
        if (!use.getNameAsString().equals(local.getNameAsString()) || LocalTypes.findDeclaration(use).orElse(null) != local
                || ConstantValues.isUnreachable(use, scope)) {
            return false;
        }
        return !ConstantValues.isReassigned(local)
                || definitions.computeIfAbsent(scope, LocalDefinitions::new).reaching(use).contains(local);
    }
}
