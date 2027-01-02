package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithArguments;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.Nodes;

/** Два последовательных чтения одного списка. В Java первым выполняется левый операнд или первый аргумент. */
public record ListReadPair(MethodCallExpr first, MethodCallExpr second, long maxIndex) {
    public static ListReadPair containing(MethodCallExpr zero) {
        Node root = zero;
        while (root.getParentNode().orElse(null) instanceof EnclosedExpr parent) {
            root = parent;
        }
        Node parent = root.getParentNode().orElse(null);
        if (parent instanceof BinaryExpr binary && binary.getOperator() != BinaryExpr.Operator.AND
                && binary.getOperator() != BinaryExpr.Operator.OR) {
            return consecutive(zero, binary.getLeft(), binary.getRight());
        }
        if (parent instanceof NodeWithArguments<?> call && call.getArguments().size() == 2) {
            return consecutive(zero, call.getArgument(0), call.getArgument(1));
        }
        return null;
    }

    private static ListReadPair consecutive(MethodCallExpr zero, Expression left, Expression right) {
        if (!(Nodes.unwrap(left) instanceof MethodCallExpr first)
                || !(Nodes.unwrap(right) instanceof MethodCallExpr second) || (first != zero && second != zero)) {
            return null;
        }
        MethodCallExpr other = first == zero ? second : first;
        if (!other.getNameAsString().equals("get") || other.getArguments().size() != 1
                || other.getScope().isEmpty() || zero.getScope().isEmpty()) {
            return null;
        }
        Expression collection = Nodes.unwrap(zero.getScope().get());
        Expression receiver = Nodes.unwrap(other.getScope().get());
        if (!collection.isNameExpr() || !receiver.isNameExpr()) {
            return null;
        }
        ListIdentity identity = ListIdentity.of(collection);
        if (identity == null || !identity.same(receiver)) {
            return null;
        }
        Long index = ConstantOperations.number(other.getArgument(0));
        return index == null || index <= 0 || index >= Integer.MAX_VALUE
                ? null : new ListReadPair(first, second, index);
    }

    public String explanation() {
        return "Сначала выполняется '" + first + "', затем '" + second + "'. Возможен IndexOutOfBoundsException. "
                + "Перед обеими операциями проверьте " + first.getScope().orElseThrow() + ".size() > " + maxIndex + ".";
    }
}
