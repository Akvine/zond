package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.IterationIndex;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Счётчик заполнения должен отличаться от индекса цикла и действительно сбрасываться после отправки. */
public record BatchCounter(Node loop, Node send, IterationIndex index) {
    public static BatchCounter of(Node loop, Node send) {
        return new BatchCounter(loop, send, IterationIndex.of(loop));
    }

    public boolean threshold(BinaryExpr test, boolean expected) {
        if (index != null && index.unique(test, expected)) {
            return true;
        }
        Expression left = Nodes.unwrap(test.getLeft());
        Expression right = Nodes.unwrap(test.getRight());
        BinaryExpr.Operator operator = test.getOperator();
        if (operator == BinaryExpr.Operator.EQUALS || operator == BinaryExpr.Operator.NOT_EQUALS) {
            boolean equal = expected == (operator == BinaryExpr.Operator.EQUALS);
            return interval(left, right, equal) || interval(right, left, equal);
        }
        if (expected && operator == BinaryExpr.Operator.GREATER_EQUALS || !expected && operator == BinaryExpr.Operator.LESS) {
            return interval(left, right, true);
        }
        if (expected && operator == BinaryExpr.Operator.LESS_EQUALS || !expected && operator == BinaryExpr.Operator.GREATER) {
            return interval(right, left, true);
        }
        return false;
    }

    public boolean interval(Expression amount, Expression bound, boolean equal) {
        long width = size(bound);
        if (equal && width == 1 || !equal && width != 1 || loop == null) {
            return false;
        }
        Expression measured = amount instanceof UnaryExpr increment ? increment.getExpression() : amount;
        if (!(LocalTypes.findDeclaration(measured).orElse(null) instanceof VariableDeclarator counter)
                || Nodes.isInside(counter, loop) || counter.getInitializer().map(IterationBounds::nonNegative).orElse(-1L) != 0
                || width < 0 && !fixed(bound)) {
            return false;
        }
        boolean increments = false;
        boolean reset = false;
        for (UnaryExpr change : loop.findAll(UnaryExpr.class)) {
            if (!IterationIndex.changes(change.getOperator()) || LocalTypes.findDeclaration(change.getExpression())
                    .orElse(null) != counter) {
                continue;
            }
            if (increments || !Evidence.before(change, send)
                    || change.getOperator() != UnaryExpr.Operator.PREFIX_INCREMENT
                    && change.getOperator() != UnaryExpr.Operator.POSTFIX_INCREMENT
                    || change == amount && change.getOperator() == UnaryExpr.Operator.POSTFIX_INCREMENT) {
                return false;
            }
            increments = true;
        }
        for (AssignExpr change : loop.findAll(AssignExpr.class)) {
            if (LocalTypes.findDeclaration(change.getTarget()).orElse(null) != counter) {
                continue;
            }
            if (change.getOperator() == AssignExpr.Operator.PLUS && !increments && Evidence.before(change, send)
                    && IterationBounds.nonNegative(change.getValue()) == 1) {
                increments = true;
                continue;
            }
            if (reset || change.getOperator() != AssignExpr.Operator.ASSIGN || !Evidence.before(send, change)
                    || Branches.areExclusive(send, change) || IterationBounds.nonNegative(change.getValue()) != 0) {
                return false;
            }
            reset = true;
        }
        return increments && reset;
    }

    public boolean fixed(Expression bound) {
        if (bound instanceof MethodCallExpr call) {
            return call.getArguments().isEmpty() && call.getNameAsString().startsWith("get");
        }
        Node declared = LocalTypes.findDeclaration(bound).orElse(null);
        return declared != null && !Nodes.isInside(declared, loop);
    }

    public static long size(Expression bound) {
        long direct = IterationBounds.nonNegative(bound);
        Expression value = LocalTypes.initialExpression(bound);
        if (direct >= 0 || !(value instanceof MethodCallExpr call) || call.getArguments().size() != 2
                || !Evidence.named(call, "min", "max") || !LibrarySymbols.on(call, "java.lang.Math")) {
            return direct;
        }
        long first = IterationBounds.nonNegative(call.getArgument(0));
        long second = IterationBounds.nonNegative(call.getArgument(1));
        if (first < 0 || second < 0) {
            return -1;
        }
        return call.getNameAsString().equals("max") ? Math.max(first, second) : Math.min(first, second);
    }
}
