package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Параметры относятся к конкретному экземпляру StatementSpec, а не к тексту SQL. */
public final class JdbcClientSettings {
    private static final int MAX_STEPS = 24;
    private static final int MAX_SETTINGS = 96;

    private JdbcClientSettings() {
    }

    /** От последних установок к первым. null означает выход ссылки наружу или неоднозначную запись. */
    public static List<MethodCallExpr> at(JdbcClientCall command, MethodCallExpr terminal) {
        MethodCallExpr sql = command.sql();
        if (sql == null) {
            return null;
        }
        if (Nodes.isInside(sql, terminal)) {
            return command.bindings();
        }
        Node scope = Nodes.enclosingCallable(terminal).orElse(null);
        if (scope == null || !Nodes.isInside(sql, scope) || sql.getEnd().isEmpty() || terminal.getEnd().isEmpty()) {
            return null;
        }
        Set<MethodCallExpr> settings = Collections.newSetFromMap(new IdentityHashMap<>());
        settings.addAll(command.bindings());
        for (NameExpr use : scope.findAll(NameExpr.class)) {
            if (use.getBegin().isEmpty() || use.getBegin().get().isBefore(sql.getEnd().get())
                    || use.getBegin().get().isAfter(terminal.getEnd().get()) || root(use) != sql) {
                continue;
            }
            if (!collect(use, terminal, settings)) {
                return null;
            }
        }
        List<MethodCallExpr> ordered = new ArrayList<>(settings);
        ordered.sort(Comparator.comparing((MethodCallExpr call) -> call.getEnd().orElseThrow()).reversed());
        return ordered;
    }

    public static boolean collect(NameExpr use, MethodCallExpr terminal, Set<MethodCallExpr> settings) {
        Expression value = use;
        for (int step = 0; step < MAX_STEPS; step++) {
            Node parent = value.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator alias) {
                return alias.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                        && !ConstantValues.isReassigned(alias);
            }
            if (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != value) {
                return parent instanceof ExpressionStmt;
            }
            String name = call.getNameAsString();
            if (call == terminal || name.equals("query") || JdbcClientCall.result(name)) {
                return true;
            }
            if (!JdbcClientCall.step(name)) {
                return false;
            }
            if (JdbcClientCall.affectsRows(name) && !ConstantValues.isUnreachable(call, null)) {
                if (settings.size() >= MAX_SETTINGS) {
                    return false;
                }
                settings.add(call);
            }
            value = call;
        }
        return false;
    }

    public static Expression root(Expression value) {
        Expression current = LocalTypes.initialExpression(value);
        for (int step = 0; step < MAX_STEPS && current instanceof MethodCallExpr call
                && JdbcClientCall.step(call.getNameAsString()) && call.getScope().isPresent(); step++) {
            current = LocalTypes.initialExpression(call.getScope().get());
        }
        return current;
    }
}
