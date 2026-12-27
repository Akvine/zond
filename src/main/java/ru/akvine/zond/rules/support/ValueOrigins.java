package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.Set;

/** Переменные с разделённым объявлением и присваиванием, включая присваивание внутри try. */
public final class ValueOrigins {
    private final Node method;
    private ReachingDefinitions flow;

    public ValueOrigins(Node method) {
        this.method = method;
    }

    public Expression source(Expression expression) {
        Expression value = LocalTypes.initialExpression(expression);
        for (int step = 0; step < 5 && value instanceof NameExpr name; step++) {
            Node declaration = LocalTypes.findDeclaration(name).orElse(null);
            if (declaration == null || !Nodes.isInside(declaration, method) || declaration instanceof Parameter) {
                break;
            }
            if (flow == null) {
                flow = ReachingDefinitions.of(method);
            }
            Set<Node> definitions = flow.definitionsOf(name).orElse(Set.of());
            if (definitions.size() != 1 || !(definitions.iterator().next() instanceof AssignExpr assignment)
                    || assignment.getOperator() != AssignExpr.Operator.ASSIGN) {
                break;
            }
            value = LocalTypes.initialExpression(assignment.getValue());
        }
        return value;
    }

    public boolean same(Expression first, Expression second) {
        Expression one = source(first);
        Expression other = source(second);
        if (one == other) {
            return true;
        }
        Node declared = LocalTypes.aliasRoot(one).orElse(null);
        return declared != null && !ConstantValues.isReassigned(declared)
                && declared == LocalTypes.aliasRoot(other).orElse(null);
    }

    public static Node parent(Node value) {
        Node parent = value.getParentNode().orElse(null);
        while (parent instanceof Expression expr && expr.isEnclosedExpr()) {
            parent = parent.getParentNode().orElse(null);
        }
        return parent;
    }

    public static long number(Expression expression) {
        Object value = ConstantValues.evaluate(expression).orElse(null);
        return value instanceof Number number ? number.longValue() : Long.MIN_VALUE;
    }
}
