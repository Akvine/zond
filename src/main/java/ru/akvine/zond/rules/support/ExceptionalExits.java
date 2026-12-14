package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import java.util.Set;

/** Исключение тоже наблюдаемо вызывающим кодом, даже когда нет явного throw. */
public final class ExceptionalExits {
    private final Node callable;
    private final boolean containsNull;
    private ReachingDefinitions definitions;

    public ExceptionalExits(Node callable) {
        this.callable = callable;
        this.containsNull = callable.findFirst(NullLiteralExpr.class).isPresent();
    }

    public boolean fails(Node operation) {
        if (operation instanceof MethodCallExpr call) {
            return call.getScope().filter(this::isNull).isPresent();
        }
        if (operation instanceof FieldAccessExpr field) {
            return isNull(field.getScope());
        }
        if (operation instanceof ArrayAccessExpr access) {
            return isNull(access.getName());
        }
        if (operation instanceof BinaryExpr binary
                && (binary.getOperator() == BinaryExpr.Operator.DIVIDE
                        || binary.getOperator() == BinaryExpr.Operator.REMAINDER)) {
            Expression divisor = Nodes.unwrap(binary.getRight());
            Expression dividend = Nodes.unwrap(binary.getLeft());
            return divisor.isIntegerLiteralExpr() && divisor.asIntegerLiteralExpr().getValue().equals("0")
                    && (dividend.isIntegerLiteralExpr() || dividend.isLongLiteralExpr());
        }
        return false;
    }

    public boolean isNull(Expression expression) {
        if (!containsNull) {
            return false;
        }
        Expression value = Nodes.unwrap(expression);
        if (value.isNullLiteralExpr()) {
            return true;
        }
        if (value.isCastExpr()) {
            return isNull(value.asCastExpr().getExpression());
        }
        if (!(value instanceof NameExpr name)) {
            return false;
        }
        if (definitions == null) {
            definitions = ReachingDefinitions.of(callable);
        }
        Set<Node> origins = definitions.definitionsOf(name).orElse(Set.of());
        return !origins.isEmpty() && origins.stream().allMatch(ExceptionalExits::assignedNull);
    }

    public static boolean assignedNull(Node node) {
        if (node instanceof VariableDeclarator variable) {
            return variable.getInitializer().map(Nodes::unwrap).filter(Expression::isNullLiteralExpr).isPresent();
        }
        return node instanceof AssignExpr assignment && Nodes.unwrap(assignment.getValue()).isNullLiteralExpr();
    }
}
