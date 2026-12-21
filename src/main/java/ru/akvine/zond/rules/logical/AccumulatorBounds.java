package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ForStmt;
import ru.akvine.zond.rules.flow.IntegralRange;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.IdentityHashMap;
import java.util.Map;

/** Верхняя оценка всех частичных сумм локального накопителя. Один расчёт на объявление в файле. */
public final class AccumulatorBounds {
    private final Map<VariableDeclarator, Boolean> fits = new IdentityHashMap<>();

    public boolean fits(AssignExpr assignment) {
        Node declared = LocalTypes.findDeclaration(assignment.getTarget()).orElse(null);
        if (!(declared instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || variable.getInitializer().isEmpty()) {
            return false;
        }
        return fits.computeIfAbsent(variable, this::bounded);
    }

    private boolean bounded(VariableDeclarator variable) {
        Node scope = Nodes.enclosingCallable(variable).orElse(null);
        if (scope == null || Nodes.isInNestedScope(variable, scope) || mutatedByUpdate(scope, variable)) {
            return false;
        }
        IntegralRange limit = IntegralRange.type(variable.getTypeAsString());
        IntegralRange sum = new NarrowingRanges().evaluate(variable.getInitializer().orElseThrow()).cast("long");
        if (!inside(sum, limit)) {
            return false;
        }
        for (AssignExpr write : scope.findAll(AssignExpr.class)) {
            if (!refersTo(write.getTarget(), variable)) {
                continue;
            }
            if (write.getOperator() != AssignExpr.Operator.PLUS && write.getOperator() != AssignExpr.Operator.MINUS) {
                return false;
            }
            IntegralRange count = executions(write, scope);
            if (count == null) {
                return false;
            }
            // Каждое слагаемое учитывается независимо, включая взаимоисключающие case и ранние выходы.
            IntegralRange term = new NarrowingRanges().evaluate(write.getValue());
            IntegralRange delta = term.arithmetic(BinaryExpr.Operator.MULTIPLY, count);
            BinaryExpr.Operator op = write.getOperator() == AssignExpr.Operator.PLUS
                    ? BinaryExpr.Operator.PLUS : BinaryExpr.Operator.MINUS;
            sum = sum.arithmetic(op, delta);
            if (!inside(sum, limit)) {
                return false;
            }
        }
        return true;
    }

    private static boolean inside(IntegralRange result, IntegralRange limit) {
        return result.min() >= limit.min() && result.max() <= limit.max();
    }

    private static IntegralRange executions(Node write, Node scope) {
        Node child = write;
        IntegralRange count = IntegralRange.of(0, 1, true);
        while (child != scope) {
            Node parent = child.getParentNode().orElse(null);
            if (parent == null) {
                return null;
            }
            if (Nodes.isLoop(parent)) {
                if (!(parent instanceof ForStmt loop) || child != loop.getBody()) {
                    return null;
                }
                long bound = iterations(loop);
                if (bound < 0) {
                    return null;
                }
                count = count.arithmetic(BinaryExpr.Operator.MULTIPLY, IntegralRange.constant(bound, true));
                if (count.min() < 0) {
                    return null;
                }
            }
            child = parent;
        }
        return count;
    }

    private static long iterations(ForStmt loop) {
        if (loop.getInitialization().size() != 1 || loop.getUpdate().size() != 1
                || !(loop.getInitialization().get(0) instanceof VariableDeclarationExpr init)
                || init.getVariables().size() != 1 || !(loop.getCompare().orElse(null) instanceof BinaryExpr test)
                || test.getOperator() != BinaryExpr.Operator.LESS
                || !(loop.getUpdate().get(0) instanceof UnaryExpr update)
                || update.getOperator() != UnaryExpr.Operator.POSTFIX_INCREMENT
                && update.getOperator() != UnaryExpr.Operator.PREFIX_INCREMENT) {
            return -1;
        }
        VariableDeclarator index = init.getVariable(0);
        if (!index.getTypeAsString().equals("int") || !refersTo(update.getExpression(), index)
                || !refersTo(test.getLeft(), index) || mutatedByUpdate(loop.getBody(), index)
                || loop.getBody().findFirst(AssignExpr.class, write -> refersTo(write.getTarget(), index)).isPresent()) {
            return -1;
        }
        Long start = index.getInitializer().flatMap(ShiftBounds::constant).orElse(null);
        Long end = ShiftBounds.constant(test.getRight()).orElse(null);
        if (start == null || end == null || start < Integer.MIN_VALUE || start > Integer.MAX_VALUE
                || end < Integer.MIN_VALUE || end > Integer.MAX_VALUE) {
            return -1;
        }
        return Math.max(0, end - start);
    }

    private static boolean refersTo(Expression expression, VariableDeclarator variable) {
        return LocalTypes.findDeclaration(expression).orElse(null) == variable;
    }

    private static boolean mutatedByUpdate(Node block, VariableDeclarator variable) {
        return block.findFirst(UnaryExpr.class, update -> ReachingDefinitions.isUpdate(update)
                && refersTo(update.getExpression(), variable)).isPresent();
    }
}
