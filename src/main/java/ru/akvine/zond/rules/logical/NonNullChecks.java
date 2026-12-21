package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

public final class NonNullChecks {
    private static final Set<String> POSITIVE_TESTS =
            Set.of("nonNull", "isNotBlank", "isNotEmpty", "hasText", "hasLength");
    private static final Set<String> NEGATIVE_TESTS = Set.of("isNull", "isEmpty", "isBlank", "isNullOrEmpty");
    private static final Set<String> ASSERTIONS = Set.of("requireNonNull", "notNull", "checkNotNull", "assertNotNull");

    private NonNullChecks() {
    }

    public static boolean provesNonNull(Expression check, boolean truth, String name) {
        if (check instanceof BinaryExpr binary
                && (binary.getOperator() == BinaryExpr.Operator.EQUALS
                        || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            boolean equal = truth == (binary.getOperator() == BinaryExpr.Operator.EQUALS);
            return comparedWith(binary.getLeft(), binary.getRight(), name, equal)
                    || comparedWith(binary.getRight(), binary.getLeft(), name, equal);
        }
        if (check.isInstanceOfExpr()) {
            return truth
                    && Nodes.unwrap(check.asInstanceOfExpr().getExpression())
                            .toString()
                            .equals(name);
        }
        return check instanceof MethodCallExpr test
                && test.getArguments().size() == 1
                && (truth ? POSITIVE_TESTS : NEGATIVE_TESTS).contains(test.getNameAsString())
                && Nodes.unwrap(test.getArgument(0)).toString().equals(name);
    }

    private static boolean comparedWith(Expression left, Expression right, String name, boolean equal) {
        return (equal ? Nodes.unwrap(right).isThisExpr() : Nodes.unwrap(right).isNullLiteralExpr())
                && Nodes.unwrap(left).toString().equals(name);
    }

    public static boolean assertsNonNull(MethodCallExpr call, String name) {
        return ASSERTIONS.contains(call.getNameAsString())
                && !call.getArguments().isEmpty()
                && Nodes.unwrap(call.getArgument(0)).toString().equals(name);
    }
}
