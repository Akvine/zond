package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ForStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ValueOrigins;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/** Движение именно того счётчика, которым задаётся страница. Перезапись и локальный сброс разрывают накопление. */
public final class OffsetCounters {
    private final Set<Node> counters = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Node, Expression> updated = new IdentityHashMap<>();
    private final Set<Node> reset = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Node loop;

    public OffsetCounters(Node loop) {
        this.loop = loop;
        if (loop instanceof LambdaExpr lambda && lambda.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().orElse(null) instanceof MethodCallExpr range
                && (range.getNameAsString().equals("range") || range.getNameAsString().equals("rangeClosed"))
                && lambda.getParameters().size() == 1) {
            counters.add(lambda.getParameter(0));
        }
        for (UnaryExpr unary : loop.findAll(UnaryExpr.class)) {
            if (change(unary) && active(unary)) {
                LocalTypes.findDeclaration(unary.getExpression()).ifPresent(variable -> {
                    counters.add(variable);
                    updated.put(variable, unary);
                });
            }
        }
        for (AssignExpr assignment : loop.findAll(AssignExpr.class)) {
            if (!active(assignment)) {
                continue;
            }
            Node variable = LocalTypes.findDeclaration(assignment.getTarget()).orElse(null);
            if (variable == null) {
                continue;
            }
            updated.put(variable, assignment);
            if (advances(assignment, variable)) {
                counters.add(variable);
            } else {
                reset.add(variable);
            }
        }
    }

    public boolean active(Expression operation) {
        return !Nodes.isInNestedScope(operation, loop) && !ConstantValues.isUnreachable(operation, loop)
                && !(loop instanceof ForStmt counter
                && counter.getInitialization().stream().anyMatch(init -> operation == init || Nodes.isInside(operation, init)));
    }

    public Expression update(Node declaration, Expression fallback) {
        return updated.getOrDefault(declaration, fallback);
    }

    public boolean moves(Node declaration, boolean pageObject) {
        if (pageObject ? !updated.containsKey(declaration) : !counters.contains(declaration) || reset.contains(declaration)) {
            return false;
        }
        if (!(declaration instanceof VariableDeclarator) || !Nodes.isInside(declaration, loop)) {
            return true;
        }
        return loop instanceof ForStmt counter
                && counter.getInitialization().stream().anyMatch(init -> Nodes.isInside(declaration, init));
    }

    public static boolean change(UnaryExpr unary) {
        return switch (unary.getOperator()) {
            case PREFIX_INCREMENT, POSTFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_DECREMENT -> true;
            default -> false;
        };
    }

    public static boolean advances(AssignExpr assignment, Node variable) {
        Expression value = Nodes.unwrap(assignment.getValue());
        return switch (assignment.getOperator()) {
            case PLUS, MINUS -> ValueOrigins.number(value) != 0;
            case ASSIGN -> advances(value, variable);
            default -> false;
        };
    }

    public static boolean advances(Expression value, Node variable) {
        if (value instanceof BinaryExpr binary) {
            boolean add = binary.getOperator() == BinaryExpr.Operator.PLUS;
            if (add || binary.getOperator() == BinaryExpr.Operator.MINUS) {
                return same(variable, binary.getLeft()) && ValueOrigins.number(binary.getRight()) != 0
                        || add && same(variable, binary.getRight()) && ValueOrigins.number(binary.getLeft()) != 0;
            }
        }
        if (value instanceof MethodCallExpr call && call.getArguments().size() == 2 && JavaApiTypes.isMath(call)
                && (call.getNameAsString().equals("addExact") || call.getNameAsString().equals("subtractExact"))) {
            return same(variable, call.getArgument(0)) && ValueOrigins.number(call.getArgument(1)) != 0;
        }
        return false;
    }

    public static boolean same(Node variable, Expression reference) {
        return LocalTypes.findDeclaration(reference).orElse(null) == variable;
    }
}
