package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** Возможен ли возврат true при заданных фактах о параметрах и вызовах. Неизвестный результат сохраняет обе ветви. */
public final class BooleanAssumptions {
    private static final int MAX_DEPTH = 24;
    private static final int MAX_TERMS = 512;
    private final Function<Expression, Optional<Boolean>> facts;
    private int remaining = MAX_TERMS;

    public BooleanAssumptions(Function<Expression, Optional<Boolean>> facts) {
        this.facts = facts;
    }

    public boolean neverTrue(MethodDeclaration method) {
        if (method.getBody().isEmpty()) {
            return false;
        }
        ControlFlow flow = new ControlFlow(method.getBody().orElseThrow());
        if (!flow.complete()) {
            return false;
        }
        ArrayDeque<ControlFlow.Block> pending = new ArrayDeque<>();
        Set<ControlFlow.Block> visited = new HashSet<>();
        pending.add(flow.entry());
        boolean rejected = false;
        while (!pending.isEmpty()) {
            ControlFlow.Block block = pending.removeFirst();
            if (!visited.add(block)) {
                continue;
            }
            if (block.node() instanceof ReturnStmt result) {
                if (result.getExpression().flatMap(this::condition).orElse(true)) {
                    return false;
                }
                rejected = true;
            }
            pending.addAll(block.successors(this::condition));
        }
        return rejected;
    }

    public Optional<Boolean> condition(Expression input) {
        return resolve(input, 0);
    }

    public Optional<Boolean> resolve(Expression input, int depth) {
        if (depth >= MAX_DEPTH || --remaining < 0) {
            return Optional.empty();
        }
        Expression current = Nodes.unwrap(input);
        if (current.isBooleanLiteralExpr()) {
            return Optional.of(current.asBooleanLiteralExpr().getValue());
        }
        Optional<Boolean> assumed = facts.apply(current);
        if (assumed.isPresent()) {
            return assumed;
        }
        if (current instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return resolve(unary.getExpression(), depth + 1).map(known -> !known);
        }
        if (current instanceof BinaryExpr binary) {
            return binary(binary, depth + 1);
        }
        if (current instanceof ConditionalExpr choice) {
            Optional<Boolean> guard = resolve(choice.getCondition(), depth + 1);
            if (guard.isPresent()) {
                return resolve(guard.get() ? choice.getThenExpr() : choice.getElseExpr(), depth + 1);
            }
            Optional<Boolean> yes = resolve(choice.getThenExpr(), depth + 1);
            return yes.isPresent() && yes.equals(resolve(choice.getElseExpr(), depth + 1)) ? yes : Optional.empty();
        }
        if (current.isNameExpr()) {
            Expression initial = LocalTypes.initialExpression(current);
            if (initial != current) {
                return resolve(initial, depth + 1);
            }
        }
        return ConstantValues.condition(current);
    }

    public Optional<Boolean> binary(BinaryExpr binary, int depth) {
        BinaryExpr.Operator op = binary.getOperator();
        if (op == BinaryExpr.Operator.AND || op == BinaryExpr.Operator.OR) {
            boolean decisive = op == BinaryExpr.Operator.OR;
            Optional<Boolean> left = resolve(binary.getLeft(), depth);
            if (left.isPresent() && left.get() == decisive) {
                return left;
            }
            Optional<Boolean> right = resolve(binary.getRight(), depth);
            if (right.isPresent() && right.get() == decisive) {
                return right;
            }
            return left.isPresent() ? right : Optional.empty();
        }
        if (op == BinaryExpr.Operator.EQUALS || op == BinaryExpr.Operator.NOT_EQUALS) {
            Optional<Boolean> left = resolve(binary.getLeft(), depth);
            Optional<Boolean> right = resolve(binary.getRight(), depth);
            if (left.isPresent() && right.isPresent()) {
                return Optional.of(left.equals(right) == (op == BinaryExpr.Operator.EQUALS));
            }
        }
        return ConstantValues.condition(binary);
    }
}
