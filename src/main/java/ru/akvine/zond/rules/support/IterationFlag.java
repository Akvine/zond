package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;

/** Числовой маркер одноразовой работы. Повторный вход исключён только после единственной обязательной записи. */
public final class IterationFlag {
    private IterationFlag() {
    }

    public static boolean changedOnce(Node site, Node loop, BinaryExpr comparison) {
        Expression left = Nodes.unwrap(comparison.getLeft());
        Expression right = Nodes.unwrap(comparison.getRight());
        return changedOnce(site, loop, left, right) || changedOnce(site, loop, right, left);
    }

    public static boolean changedOnce(Node site, Node loop, Expression name, Expression expected) {
        if (!name.isNameExpr() || !(LocalTypes.findDeclaration(name).orElse(null) instanceof VariableDeclarator local)
                || !(local.getParentNode().orElse(null) instanceof VariableDeclarationExpr) || Nodes.isInside(local, loop)
                || !local.getTypeAsString().equals("int") && !local.getTypeAsString().equals("long")) {
            return false;
        }
        Long old = IterationValues.number(expected);
        if (old == null) {
            return false;
        }
        Expression write = null;
        for (UnaryExpr update : loop.findAll(UnaryExpr.class)) {
            if (IterationIndex.changes(update.getOperator())
                    && LocalTypes.findDeclaration(update.getExpression()).orElse(null) == local) {
                if (write != null) {
                    return false;
                }
                write = update;
            }
        }
        for (AssignExpr assign : loop.findAll(AssignExpr.class)) {
            if (LocalTypes.findDeclaration(assign.getTarget()).orElse(null) == local) {
                if (write != null || !changes(assign, old, local)) {
                    return false;
                }
                write = assign;
            }
        }
        return write != null && IterationUse.alwaysAssigned(site, write, loop);
    }

    public static boolean changes(AssignExpr write, long expected, VariableDeclarator local) {
        Long amount = IterationValues.number(write.getValue());
        if (amount == null) {
            return false;
        }
        // Составное присваивание в int отбрасывает старшие разряды даже у long-операнда.
        long value = local.getTypeAsString().equals("int") ? amount.intValue() : amount;
        return switch (write.getOperator()) {
            case ASSIGN -> value != expected;
            case PLUS, MINUS -> value != 0;
            default -> false;
        };
    }
}
