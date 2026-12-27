package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import ru.akvine.zond.rules.exceptions.FloatingInput;

/** Проверяет, как сработают условия валидации, если разобранное число равно NaN. */
public final class NaNValidationPath {
    private static final Set<String> ASSERTIONS = Set.of("checkArgument", "isTrue", "state", "verify");
    private static final int MAX_DEPTH = 16;
    private final FloatingInput input;

    public NaNValidationPath(FloatingInput input) {
        this.input = input;
    }

    public static boolean ordered(BinaryExpr comparison) {
        return switch (comparison.getOperator()) {
            case LESS, LESS_EQUALS, GREATER, GREATER_EQUALS -> true;
            default -> false;
        };
    }

    public boolean bypasses(IfStmt check) {
        if (!matches(check.getCondition(), false)) {
            return false;
        }
        if (Guards.guardedByBranch(check, (expression, truth) ->
                whenNaN(expression, MAX_DEPTH).filter(result -> !result.equals(truth)).isPresent())) {
            return false;
        }
        return check.getElseStmt().filter(this::rejectsNaN).isEmpty() && !hasOtherCheck(check);
    }

    public static boolean rejects(Statement statement) {
        if (statement instanceof BlockStmt block) {
            return block.getStatements().stream().anyMatch(NaNValidationPath::rejects);
        }
        if (statement.isThrowStmt()) {
            return true;
        }
        if (statement.isReturnStmt()) {
            return statement.asReturnStmt().getExpression().map(Nodes::unwrap)
                    .filter(Expression::isBooleanLiteralExpr).filter(e -> !e.asBooleanLiteralExpr().getValue()).isPresent();
        }
        if (statement.isExpressionStmt()
                && statement.asExpressionStmt().getExpression() instanceof MethodCallExpr call) {
            String method = call.getNameAsString();
            if (method.equals("reject") || method.equals("rejectValue") || method.equals("addError")) {
                return true;
            }
            if ((method.equals("add") || method.equals("put")) && call.getScope().isPresent()) {
                String name = MethodCalls.receiverName(call.getScope().get()).toLowerCase(Locale.ROOT);
                return name.contains("error") || name.contains("violation") || name.contains("problem");
            }
        }
        return false;
    }

    private boolean hasOtherCheck(IfStmt check) {
        Node boundary = Nodes.enclosingCallable(check).orElse(null);
        for (Node node = check; node != null && node != boundary; node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr) {
                break;
            }
            if (!(node.getParentNode().orElse(null) instanceof BlockStmt block)) {
                continue;
            }
            boolean after = false;
            for (Statement sibling : block.getStatements()) {
                if (sibling == node) {
                    after = true;
                } else if (rejectsNaN(sibling)) {
                    return true;
                } else if (after && mayAcceptEarly(sibling)) {
                    return false;
                }
            }
        }
        return false;
    }

    private boolean rejectsNaN(Statement statement) {
        if (statement instanceof IfStmt branch) {
            return matches(branch.getCondition(), true) && rejects(branch.getThenStmt())
                    || matches(branch.getCondition(), false) && branch.getElseStmt().filter(NaNValidationPath::rejects).isPresent();
        }
        if (statement instanceof ReturnStmt result) {
            return result.getExpression().filter(value -> matches(value, false)).isPresent();
        }
        if (statement instanceof BlockStmt block) {
            for (Statement child : block.getStatements()) {
                if (rejectsNaN(child)) {
                    return true;
                }
                if (mayAcceptEarly(child)) {
                    return false;
                }
            }
        }
        return statement.isExpressionStmt() && statement.asExpressionStmt().getExpression() instanceof MethodCallExpr call
                && ASSERTIONS.contains(call.getNameAsString()) && !call.getArguments().isEmpty()
                && matches(call.getArgument(0), false);
    }

    private boolean mayAcceptEarly(Statement statement) {
        return statement.findFirst(ReturnStmt.class, result -> !Nodes.isInNestedScope(result, statement)
                && !rejects(result) && !rejectsNaN(result)).isPresent();
    }

    private boolean matches(Expression expression, boolean value) {
        return whenNaN(expression, MAX_DEPTH).filter(actual -> actual == value).isPresent();
    }

    private Optional<Boolean> whenNaN(Expression condition, int remaining) {
        if (remaining <= 0) {
            return Optional.empty();
        }
        Expression current = Nodes.unwrap(condition);
        if (current.isBooleanLiteralExpr()) {
            return Optional.of(current.asBooleanLiteralExpr().getValue());
        }
        if (current instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return whenNaN(unary.getExpression(), remaining - 1).map(result -> !result);
        }
        if (current instanceof BinaryExpr binary) {
            return comparison(binary, remaining);
        }
        if (current instanceof MethodCallExpr method && testsInput(method)) {
            return switch (method.getNameAsString()) {
                case "isNaN" -> Optional.of(true);
                case "isFinite", "isInfinite" -> Optional.of(false);
                default -> Optional.empty();
            };
        }
        return Optional.empty();
    }

    private boolean testsInput(MethodCallExpr test) {
        if (test.getArguments().isEmpty()) {
            return test.getScope().filter(input::same).isPresent();
        }
        return test.getArguments().size() == 1 && input.same(test.getArgument(0))
                && (MethodCalls.isStaticCallOn(test, "java.lang.Double") || MethodCalls.isStaticCallOn(test, "java.lang.Float"));
    }

    private Optional<Boolean> comparison(BinaryExpr binary, int remaining) {
        Expression left = binary.getLeft();
        Expression right = binary.getRight();
        BinaryExpr.Operator operator = binary.getOperator();
        if (operator == BinaryExpr.Operator.AND || operator == BinaryExpr.Operator.OR) {
            boolean decisive = operator == BinaryExpr.Operator.OR;
            Optional<Boolean> first = whenNaN(left, remaining - 1);
            if (first.filter(value -> value == decisive).isPresent()) {
                return first;
            }
            Optional<Boolean> second = whenNaN(right, remaining - 1);
            if (first.isPresent() || second.filter(value -> value == decisive).isPresent()) {
                return second;
            }
            return Optional.empty();
        }
        if (ordered(binary) && (input.same(left) || input.same(right))) {
            return Optional.of(false);
        }
        if ((operator == BinaryExpr.Operator.NOT_EQUALS || operator == BinaryExpr.Operator.EQUALS)
                && input.same(left) && input.same(right)
                && (primitive(left) || primitive(right))) {
            return Optional.of(operator == BinaryExpr.Operator.NOT_EQUALS);
        }
        return Optional.empty();
    }

    private boolean primitive(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value instanceof MethodCallExpr call) {
            return call.getNameAsString().equals("doubleValue") || call.getNameAsString().equals("floatValue")
                    || call.getNameAsString().equals("parseDouble") || call.getNameAsString().equals("parseFloat");
        }
        return LocalTypes.typeOf(value).filter(type -> type.equals("double") || type.equals("float")).isPresent();
    }
}
