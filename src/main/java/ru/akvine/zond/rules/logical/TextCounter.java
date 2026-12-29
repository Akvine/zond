package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ForStmt;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.CounterProgression;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ShiftBounds;

/** Счётчик int без изменений внутри тела. Не предполагаем, что каждая итерация дойдёт до чтения строки. */
public record TextCounter(ForStmt loop, VariableDeclarator variable, long first, long step, Limit limit) {
    public static TextCounter of(Node use, Node declaration) {
        if (!(declaration instanceof VariableDeclarator variable) || !variable.getTypeAsString().equals("int")
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr expression)
                || !(expression.getParentNode().orElse(null) instanceof ForStmt loop)
                || loop.getUpdate().size() != 1 || !Nodes.isInside(use, loop.getBody())
                || Nodes.isInNestedScope(use, loop)) {
            return null;
        }
        Long initial = variable.getInitializer().map(ConstantOperations::number).orElse(null);
        if (initial == null || initial < 0 || initial > Integer.MAX_VALUE) {
            return null;
        }
        long step = CounterProgression.stride(loop.getUpdate().get(0), variable.getNameAsString());
        if (step == 0 || step < -Integer.MAX_VALUE || step > Integer.MAX_VALUE) {
            return null;
        }
        Limit limit = Limit.of(loop, variable);
        if (limit != null && !limit.permits(initial)) {
            return null;
        }
        TextCounter counter = new TextCounter(loop, variable, initial, step, limit);
        return counter.changedInBody() ? null : counter;
    }

    public boolean changedInBody() {
        return loop.getBody().findFirst(AssignExpr.class, write -> refersToCounter(write.getTarget())).isPresent()
                || loop.getBody().findFirst(UnaryExpr.class, update -> switch (update.getOperator()) {
                    case POSTFIX_INCREMENT, PREFIX_INCREMENT, POSTFIX_DECREMENT, PREFIX_DECREMENT ->
                            refersToCounter(update.getExpression());
                    default -> false;
                }).isPresent();
    }

    public boolean refersToCounter(Expression value) {
        return CounterProgression.counter(value, variable.getNameAsString())
                && LocalTypes.findDeclaration(Nodes.unwrap(value)).orElse(null) == variable;
    }

    public Long maximum() {
        Long last = last();
        return last == null ? null : Long.valueOf(Math.max(first, last));
    }

    public Long minimum() {
        if (step > 0) {
            return first;
        }
        Long last = last();
        return last == null ? null : Long.valueOf(Math.min(first, last));
    }

    public Long last() {
        if (limit == null || !limit.movesTowardsEnd(step)) {
            return null;
        }
        Long exit = CounterProgression.exit(first, limit.end(), step, limit.strict(), false);
        return exit == null ? null : exit - step;
    }

    public record Limit(BinaryExpr.Operator operator, long end) {
        public static Limit of(ForStmt loop, VariableDeclarator variable) {
            Expression condition = loop.getCompare().map(Nodes::unwrap).orElse(null);
            if (!(condition instanceof BinaryExpr comparison)) {
                return null;
            }
            BinaryExpr.Operator operator = comparison.getOperator();
            Expression value = comparison.getRight();
            if (LocalTypes.findDeclaration(comparison.getLeft()).orElse(null) != variable) {
                if (LocalTypes.findDeclaration(value).orElse(null) != variable) {
                    return null;
                }
                operator = ShiftBounds.reverse(operator);
                value = comparison.getLeft();
            }
            Long bound = ConstantOperations.number(value);
            return bound == null || !TextWindow.Position.fits(bound) ? null : new Limit(operator, bound);
        }

        public boolean permits(long first) {
            return switch (operator) {
                case LESS -> first < end;
                case LESS_EQUALS -> first <= end;
                case GREATER -> first > end;
                case GREATER_EQUALS -> first >= end;
                case EQUALS -> first == end;
                case NOT_EQUALS -> first != end;
                default -> true;
            };
        }

        public boolean movesTowardsEnd(long step) {
            return switch (operator) {
                case LESS, LESS_EQUALS -> step > 0;
                case GREATER, GREATER_EQUALS -> step < 0;
                default -> false;
            };
        }

        public boolean strict() {
            return operator == BinaryExpr.Operator.LESS || operator == BinaryExpr.Operator.GREATER;
        }
    }
}
