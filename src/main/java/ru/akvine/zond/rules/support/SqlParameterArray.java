package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;

/** Точный элемент Object[] в момент передачи параметров JDBC, с учётом записей через локальные ссылки. */
public final class SqlParameterArray {
    private SqlParameterArray() {
    }

    public static boolean array(Expression source) {
        return source instanceof ArrayInitializerExpr || source instanceof ArrayCreationExpr;
    }

    public static Expression element(Expression source, SqlParameterBinding parameter, MethodCallExpr call) {
        ArrayInitializerExpr values = source instanceof ArrayCreationExpr array ? array.getInitializer().orElse(null)
                : source instanceof ArrayInitializerExpr init ? init : null;
        Expression selected = values == null ? null : parameter.selected(values.getValues());
        if (Nodes.isInside(source, call)) {
            return selected;
        }
        Node scope = Nodes.enclosingCallable(call).orElse(null);
        if (scope == null || !Nodes.isInside(source, scope) || call.getBegin().isEmpty()) {
            return null;
        }
        for (NameExpr use : scope.findAll(NameExpr.class)) {
            if (use.getBegin().isEmpty() || !use.getBegin().get().isBefore(call.getBegin().get())
                    || LocalTypes.initialExpression(use) != source || Branches.areExclusive(use, call)) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator alias && !ConstantValues.isReassigned(alias)) {
                continue;
            }
            if (!(parent instanceof ArrayAccessExpr access) || access.getName() != use) {
                return null;
            }
            if (!(access.getParentNode().orElse(null) instanceof AssignExpr assignment) || assignment.getTarget() != access) {
                continue;
            }
            Integer index = NumericTypes.intConstant(access.getIndex()).orElse(null);
            if (index != null && index != parameter.index()) {
                continue;
            }
            boolean certain = index != null && assignment.getOperator() == AssignExpr.Operator.ASSIGN
                    && assignment.getParentNode().orElse(null) instanceof ExpressionStmt statement
                    && statement.getParentNode().orElse(null) instanceof BlockStmt block && Nodes.isInside(call, block);
            selected = certain ? assignment.getValue() : null;
        }
        return selected;
    }
}
