package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;

import java.util.Optional;

/**
 * Проверяет контракт equals на двух разных экземплярах предка и наследника.
 * Сравнение типов или вызов canEqual должны исключить все пути к возврату true.
 */
public final class EqualityGuards {
    public enum Guard {
        SAME_CLASS, OWN_TYPE, RECIPROCAL, CAN_EQUAL
    }

    private final MethodDeclaration method;
    private final String owner;
    private final Guard guard;
    private boolean tested;

    public EqualityGuards(MethodDeclaration method, ClassOrInterfaceDeclaration owner, Guard guard) {
        this.method = method;
        this.owner = owner.getNameAsString();
        this.guard = guard;
    }

    public boolean required() {
        if (ConstantValues.isReassigned(method.getParameter(0))) {
            return false;
        }
        BooleanAssumptions assumptions = new BooleanAssumptions(this::fact);
        return assumptions.neverTrue(method) && tested;
    }

    public Optional<Boolean> fact(Expression expression) {
        if (guard == Guard.RECIPROCAL && expression instanceof MethodCallExpr call
                && call.getNameAsString().equals("canEqual") && call.getScope().filter(this::other).isPresent()
                && call.getArguments().size() == 1 && self(call.getArgument(0))) {
            return rejected();
        }
        if ((guard == Guard.CAN_EQUAL || guard == Guard.OWN_TYPE) && expression instanceof InstanceOfExpr test
                && LocalTypes.typeName(test.getType()).equals(owner) && other(test.getExpression())) {
            return rejected();
        }
        if (expression instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.EQUALS
                || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            boolean negate = binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS;
            return equal(binary.getLeft(), binary.getRight()).map(value -> value != negate);
        }
        if (expression instanceof MethodCallExpr call && comparesClass()) {
            if (MethodCalls.isObjectsEquality(call)) {
                return sameClass(call.getArgument(0), call.getArgument(1));
            }
            if (call.getNameAsString().equals("equals") && call.getArguments().size() == 1
                    && call.getScope().isPresent()) {
                return sameClass(call.getScope().orElseThrow(), call.getArgument(0));
            }
        }
        return Optional.empty();
    }

    public Optional<Boolean> rejected() {
        tested = true;
        return Optional.of(false);
    }

    public boolean comparesClass() {
        return guard == Guard.SAME_CLASS || guard == Guard.CAN_EQUAL;
    }

    public Optional<Boolean> equal(Expression first, Expression second) {
        if (other(first) && (Nodes.unwrap(second).isNullLiteralExpr() || self(second))
                || other(second) && (Nodes.unwrap(first).isNullLiteralExpr() || self(first))) {
            return Optional.of(false);
        }
        return comparesClass() ? sameClass(first, second) : Optional.empty();
    }

    public Optional<Boolean> sameClass(Expression first, Expression second) {
        if (otherClass(first) && ownClass(second) || otherClass(second) && ownClass(first)) {
            return rejected();
        }
        return Optional.empty();
    }

    public boolean otherClass(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        return value instanceof MethodCallExpr call && getClassCall(call) && call.getScope().filter(this::other).isPresent();
    }

    public boolean ownClass(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        if (value.isClassExpr()) {
            return LocalTypes.typeName(value.asClassExpr().getType()).equals(owner);
        }
        return value instanceof MethodCallExpr call && getClassCall(call)
                && call.getScope().map(this::self).orElse(true);
    }

    public static boolean getClassCall(MethodCallExpr call) {
        return call.getNameAsString().equals("getClass") && call.getArguments().isEmpty();
    }

    public boolean self(Expression input) {
        Expression value = reference(input);
        return value.isThisExpr() && value.asThisExpr().getTypeName().isEmpty();
    }

    public boolean other(Expression input) {
        Expression value = reference(input);
        Node declaration = LocalTypes.findDeclaration(value).orElse(null);
        if (declaration == method.getParameter(0)) {
            return true;
        }
        return declaration instanceof TypePatternExpr binding && !ConstantValues.isReassigned(binding)
                && binding.getParentNode().orElse(null) instanceof InstanceOfExpr check
                && LocalTypes.findDeclaration(reference(check.getExpression())).orElse(null) == method.getParameter(0);
    }

    public static Expression reference(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        for (int step = 0; step < 6 && value.isCastExpr(); step++) {
            value = LocalTypes.initialExpression(value.asCastExpr().getExpression());
        }
        return value;
    }
}
