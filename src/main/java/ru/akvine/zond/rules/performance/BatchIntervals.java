package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

/** Проверка границы пакета относится к отправке. Если добавление строки под тем же условием, пакет не копится. */
public final class BatchIntervals {
    private BatchIntervals() {
    }

    public static boolean grouped(Node send, Node added, Node loop) {
        BatchCounter counter = BatchCounter.of(loop, send);
        Node child = send;
        for (Node node = send.getParentNode().orElse(null); node != null && node != loop;
             child = node, node = node.getParentNode().orElse(null)) {
            if (node instanceof IfStmt branch && child != branch.getCondition()
                    && (added == null || !Nodes.isInside(added, child))
                    && boundary(branch.getCondition(), branch.getThenStmt() == child, counter)) {
                return true;
            }
            if (node instanceof BlockStmt block && child instanceof Statement current) {
                for (Statement previous : block.getStatements()) {
                    if (previous == current) {
                        break;
                    }
                    if (previous instanceof IfStmt branch && branch.getElseStmt().isEmpty()
                            && Loops.skipsRest(branch.getThenStmt()) && boundary(branch.getCondition(), false, counter)
                            && (added == null || !Nodes.isInside(added, block)
                            || Evidence.before(added, previous))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static boolean boundary(Expression test, boolean expected, BatchCounter counter) {
        Expression condition = Nodes.unwrap(test);
        if (condition instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return boundary(unary.getExpression(), !expected, counter);
        }
        if (!(condition instanceof BinaryExpr binary)) {
            return false;
        }
        BinaryExpr.Operator operator = binary.getOperator();
        if (expected && operator == BinaryExpr.Operator.AND || !expected && operator == BinaryExpr.Operator.OR) {
            return boundary(binary.getLeft(), expected, counter) || boundary(binary.getRight(), expected, counter);
        }
        if (expected && operator == BinaryExpr.Operator.OR || !expected && operator == BinaryExpr.Operator.AND) {
            return boundary(binary.getLeft(), expected, counter) && boundary(binary.getRight(), expected, counter);
        }
        if (counter.threshold(binary, expected)) {
            return true;
        }
        Expression left = Nodes.unwrap(binary.getLeft());
        Expression right = Nodes.unwrap(binary.getRight());
        if (expected && operator == BinaryExpr.Operator.EQUALS || !expected && operator == BinaryExpr.Operator.NOT_EQUALS) {
            return modulo(left) || modulo(right) || sizeLimit(left, right) || sizeLimit(right, left);
        }
        return expected && (operator == BinaryExpr.Operator.GREATER_EQUALS && sizeLimit(left, right)
                || operator == BinaryExpr.Operator.LESS_EQUALS && sizeLimit(right, left));
    }

    public static boolean modulo(Expression value) {
        if (!(value instanceof BinaryExpr binary)) {
            return false;
        }
        if (binary.getOperator() == BinaryExpr.Operator.REMAINDER) {
            long width = IterationBounds.nonNegative(binary.getRight());
            return width < 0 || width > 1;
        }
        return binary.getOperator() == BinaryExpr.Operator.BINARY_AND && IterationBounds.nonNegative(binary.getRight()) > 0;
    }

    public static boolean sizeLimit(Expression actual, Expression expected) {
        if (!(actual instanceof MethodCallExpr call) || !call.getNameAsString().equals("size")) {
            return false;
        }
        long width = IterationBounds.nonNegative(expected);
        return width < 0 || width > 1;
    }
}
