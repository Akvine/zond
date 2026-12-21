package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.AssertedValues;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.InclusiveArrayBound;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.Set;
import java.util.function.Predicate;

/** Число элементов, необходимое для конкретного доступа к строке или массиву. */
public record MinimumLength(NameExpr value, long needed, boolean array) {
    private static final Set<String> NON_EMPTY = Set.of("hasText", "hasLength", "isNotBlank", "isNotEmpty");
    private static final Set<String> EMPTY = Set.of("isBlank", "isEmpty");
    private static final Set<String> FRAGMENTS = Set.of("startsWith", "endsWith", "contains", "equals");

    public static long required(MethodCallExpr call) {
        long required = 0;
        for (Expression argument : call.getArguments()) {
            Expression position = Nodes.unwrap(argument);
            Long literal = ConstantOperations.number(position);
            if (literal != null && literal >= 0 && literal <= Integer.MAX_VALUE) {
                required = Math.max(required, literal + (call.getNameAsString().equals("charAt") ? 1 : 0));
            } else if (position instanceof BinaryExpr offset && offset.getOperator() == BinaryExpr.Operator.MINUS
                    && offset.getLeft() instanceof MethodCallExpr length && length.getNameAsString().equals("length")
                    && length.getScope().isPresent() && call.getScope().equals(length.getScope())) {
                Long delta = ConstantOperations.number(offset.getRight());
                if (delta != null && delta > 0) {
                    required = Math.max(required, delta);
                }
            }
        }
        return required;
    }

    public boolean proven(Node access) {
        if (needed <= 0) {
            return false;
        }
        return Guards.isProven(access, this::sufficient, call -> false) || earlierAccess(access);
    }

    private boolean sufficient(Expression check, boolean truth) {
        if (evaluated(check)) {
            return true;
        }
        if (check instanceof BinaryExpr comparison) {
            return atLeast(comparison, truth, this::length, needed, true);
        }
        if (array || !(check instanceof MethodCallExpr call)) {
            return false;
        }
        boolean receiver = call.getScope().filter(this::sameValue).isPresent();
        String operation = call.getNameAsString();
        if (truth && receiver && FRAGMENTS.contains(operation) && call.getArguments().size() == 1) {
            return ConstantValues.evaluate(call.getArgument(0))
                    .filter(text -> text instanceof String literal && literal.length() >= needed).isPresent();
        }
        if (needed != 1 || !(truth ? NON_EMPTY : EMPTY).contains(operation)) {
            return false;
        }
        return receiver && call.getArguments().isEmpty()
                || call.getArguments().size() == 1 && sameValue(call.getArgument(0));
    }

    public static boolean atLeast(BinaryExpr comparison, boolean truth, Predicate<Expression> subject, long required,
                                  boolean nonNegative) {
        BinaryExpr.Operator op = truth ? comparison.getOperator() : ShiftBounds.negate(comparison.getOperator());
        Expression other = comparison.getRight();
        if (!subject.test(Nodes.unwrap(comparison.getLeft()))) {
            if (!subject.test(Nodes.unwrap(other))) {
                return false;
            }
            op = ShiftBounds.reverse(op);
            other = comparison.getLeft();
        }
        Long bound = ConstantOperations.number(other);
        if (bound == null) {
            return false;
        }
        return switch (op) {
            case GREATER -> bound >= required - 1;
            case GREATER_EQUALS, EQUALS -> bound >= required;
            case NOT_EQUALS -> nonNegative && required == 1 && bound == 0;
            default -> false;
        };
    }

    private boolean length(Expression expression) {
        Expression size = LocalTypes.stableLocal(expression)
                .flatMap(variable -> variable.getInitializer()).map(Nodes::unwrap).orElse(expression);
        if (array) {
            return size instanceof FieldAccessExpr field && field.getNameAsString().equals("length")
                    && sameValue(field.getScope());
        }
        return size instanceof MethodCallExpr call && call.getNameAsString().equals("length")
                && call.getArguments().isEmpty() && call.getScope().filter(this::sameValue).isPresent();
    }

    private boolean sameValue(Expression expression) {
        if (!(Nodes.unwrap(expression) instanceof NameExpr name)
                || !name.getNameAsString().equals(value.getNameAsString())) {
            return false;
        }
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        return declared != null && declared == LocalTypes.findDeclaration(name).orElse(null)
                && (InclusiveArrayBound.stable(declared) || AssertedValues.sameValue(name, value));
    }

    private boolean earlierAccess(Node access) {
        for (Node node = access; node != null; node = node.getParentNode().orElse(null)) {
            Node parent = node.getParentNode().orElse(null);
            if (parent instanceof IfStmt branch && node != branch.getCondition() && evaluated(branch.getCondition())) {
                return true;
            }
            if (parent instanceof BinaryExpr binary && node == binary.getRight() && evaluated(binary.getLeft())) {
                return true;
            }
            if (parent instanceof BlockStmt block) {
                for (Statement earlier : block.getStatements()) {
                    if (earlier == node) {
                        break;
                    }
                    if (earlier.isExpressionStmt() && evaluated(earlier.asExpressionStmt().getExpression())) {
                        return true;
                    }
                }
            }
            if (node instanceof LambdaExpr || node instanceof CallableDeclaration<?>) {
                break;
            }
        }
        return false;
    }

    private boolean evaluated(Expression root) {
        if (array) {
            return root.findFirst(ArrayAccessExpr.class, previous -> sameValue(previous.getName())
                    && reachesIndex(previous.getIndex()) && alwaysEvaluated(previous, root)).isPresent();
        }
        return root.findFirst(MethodCallExpr.class, previous ->
                (previous.getNameAsString().equals("charAt") || previous.getNameAsString().equals("substring"))
                        && previous.getScope().filter(this::sameValue).isPresent() && required(previous) >= needed
                        && alwaysEvaluated(previous, root)).isPresent();
    }

    private boolean reachesIndex(Expression index) {
        Long previous = ConstantOperations.number(index);
        return previous != null && previous >= needed - 1;
    }

    private static boolean alwaysEvaluated(Node child, Expression root) {
        for (Node node = child; node != root; node = node.getParentNode().orElseThrow()) {
            Node parent = node.getParentNode().orElse(null);
            if (parent == null || parent instanceof LambdaExpr || parent instanceof ObjectCreationExpr
                    || parent instanceof ConditionalExpr choice && choice.getCondition() != node
                    || parent instanceof BinaryExpr binary && binary.getRight() == node
                    && (binary.getOperator() == BinaryExpr.Operator.AND || binary.getOperator() == BinaryExpr.Operator.OR)) {
                return false;
            }
        }
        return true;
    }
}
