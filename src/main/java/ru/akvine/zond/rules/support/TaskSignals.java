package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.WhileStmt;
import java.util.Set;

/** Нормализация условий, при которых читатель действительно наблюдает сигнал публикации. */
public final class TaskSignals {
    private TaskSignals() {}

    public static Expression observed(Expression expression, boolean branch) {
        return observed(expression, branch, 16);
    }

    public static Expression observed(Expression expression, boolean branch, int depth) {
        if (depth <= 0) {
            return null;
        }
        Expression condition = Nodes.unwrap(expression);
        if (condition instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return observed(unary.getExpression(), !branch, depth - 1);
        }
        if (condition.isNameExpr() && LocalTypes.findDeclaration(condition).orElse(null) instanceof VariableDeclarator v
                && !(v.getParentNode().orElse(null) instanceof FieldDeclaration)
                && v.getInitializer().isPresent() && !ConstantValues.isReassigned(v)) {
            return observed(v.getInitializer().get(), branch, depth - 1);
        }
        if (condition instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.EQUALS
                || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            boolean equal = branch == (binary.getOperator() == BinaryExpr.Operator.EQUALS);
            if (binary.getRight().isBooleanLiteralExpr()) {
                return observed(binary.getLeft(), equal == binary.getRight().asBooleanLiteralExpr().getValue(), depth - 1);
            }
            if (binary.getLeft().isBooleanLiteralExpr()) {
                return observed(binary.getRight(), equal == binary.getLeft().asBooleanLiteralExpr().getValue(), depth - 1);
            }
        }
        return branch ? condition : null;
    }

    public static boolean alreadyTrue(Expression flag) {
        Expression initial = LocalTypes.findInitializer(flag).map(Nodes::unwrap).orElse(null);
        if (initial == null) {
            return false;
        }
        if (initial.isObjectCreationExpr() && initial.asObjectCreationExpr().getArguments().size() == 1) {
            initial = Nodes.unwrap(initial.asObjectCreationExpr().getArgument(0));
        }
        return initial.isBooleanLiteralExpr() && initial.asBooleanLiteralExpr().getValue();
    }

    public static MethodCallExpr successfulPoll(Expression condition, boolean branch) {
        Expression value = Nodes.unwrap(condition);
        if (value instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return successfulPoll(unary.getExpression(), !branch);
        }
        if (!(value instanceof BinaryExpr test)
                || test.getOperator() != BinaryExpr.Operator.NOT_EQUALS && test.getOperator() != BinaryExpr.Operator.EQUALS
                || branch != (test.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            return null;
        }
        Expression read = test.getRight().isNullLiteralExpr() ? test.getLeft()
                : test.getLeft().isNullLiteralExpr() ? test.getRight() : null;
        if (read != null && LocalTypes.initialExpression(read) instanceof MethodCallExpr call
                && Evidence.named(call, "poll", "pollFirst", "pollLast", "peek", "peekFirst", "peekLast")) {
            return call;
        }
        return null;
    }

    public static boolean threadBuilder(Expression scope) {
        Expression current = scope;
        while (current instanceof MethodCallExpr call && call.getScope().isPresent()) {
            String name = call.getNameAsString();
            current = Nodes.unwrap(call.getScope().get());
            if (name.equals("ofVirtual") || name.equals("ofPlatform")) {
                return current.toString().equals("Thread") || current.toString().equals("java.lang.Thread");
            }
            if (!Set.of("name", "inheritInheritableThreadLocals", "uncaughtExceptionHandler", "daemon", "priority",
                    "stackSize", "group").contains(name)) {
                return false;
            }
        }
        return false;
    }

    public static boolean directExecutor(Expression initializer) {
        if (initializer instanceof MethodReferenceExpr reference) {
            return reference.getIdentifier().equals("run") && (reference.getScope().toString().equals("Runnable")
                    || reference.getScope().toString().equals("java.lang.Runnable"));
        }
        if (!(initializer instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1
                || !(lambda.getExpressionBody().orElse(null) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("run") || !call.getArguments().isEmpty()) {
            return false;
        }
        return call.getScope().filter(Expression::isNameExpr)
                .filter(name -> name.asNameExpr().getNameAsString().equals(lambda.getParameter(0).getNameAsString()))
                .isPresent();
    }

    public static boolean exits(Statement statement) {
        if (statement.isBlockStmt()) {
            return statement.asBlockStmt().getStatements().getLast().filter(TaskSignals::exits).isPresent();
        }
        return statement.isReturnStmt() || statement.isThrowStmt();
    }

    /** Прерванное ожидание или выход через break не доказывают, что флаг прочитан как true. */
    public static boolean spinWait(WhileStmt loop) {
        Statement body = loop.getBody();
        if (body.isBlockStmt()) {
            return body.asBlockStmt().getStatements().stream().allMatch(TaskSignals::spinStep);
        }
        return spinStep(body);
    }

    public static boolean spinStep(Statement statement) {
        if (statement.isEmptyStmt()) {
            return true;
        }
        if (!statement.isExpressionStmt() || !statement.asExpressionStmt().getExpression().isMethodCallExpr()) {
            return false;
        }
        MethodCallExpr call = statement.asExpressionStmt().getExpression().asMethodCallExpr();
        return call.getArguments().isEmpty()
                && call.getScope().filter(scope -> scope.toString().equals("Thread")).isPresent()
                && (call.getNameAsString().equals("onSpinWait") || call.getNameAsString().equals("yield"));
    }
}
