package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.DoStmt;

import java.util.Set;

/** Целочисленная выборка JDK. Начало входит в диапазон, правая граница не входит. */
public record RandomDraw(MethodCallExpr source, Expression origin, Expression bound, boolean wide) {
    private static final Set<String> STAGES = Set.of("filter", "peek", "limit", "skip", "sorted", "distinct",
            "takeWhile", "dropWhile", "parallel", "sequential", "unordered");

    public static boolean generatorMethod(String name) {
        return name.equals("nextInt") || name.equals("nextLong") || name.equals("ints") || name.equals("longs");
    }

    public static boolean stream(String name) {
        return name.equals("ints") || name.equals("longs");
    }

    public static RandomDraw generator(MethodCallExpr call) {
        String name = call.getNameAsString();
        int arity = call.getArguments().size();
        if (!generatorMethod(name) || (stream(name) ? arity < 2 || arity > 3 : arity < 1 || arity > 2)
                || call.getScope().filter(RandomSampleLoop::generator).isEmpty()) {
            return null;
        }
        Expression lower = arity == 1 ? null : call.getArgument(arity - 2);
        return new RandomDraw(call, lower, call.getArgument(arity - 1), name.equals("longs") || name.equals("nextLong"));
    }

    public static RandomDraw value(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (name.equals("nextInt") || name.equals("nextLong")) {
            return generator(call);
        }
        if (!(name.equals("orElseThrow") && call.getArguments().size() <= 1
                || (name.equals("getAsInt") || name.equals("getAsLong")) && call.getArguments().isEmpty())) {
            return null;
        }
        if (!(call.getScope().map(LocalTypes::initialExpression).orElse(null) instanceof MethodCallExpr terminal)
                || !Evidence.named(terminal, "findFirst", "findAny") || !terminal.getArguments().isEmpty()) {
            return null;
        }
        MethodCallExpr current = terminal;
        for (int step = 0; step < 12; step++) {
            if (!(current.getScope().map(LocalTypes::initialExpression).orElse(null) instanceof MethodCallExpr previous)) {
                break;
            }
            if (stream(previous.getNameAsString())) {
                return generator(previous);
            }
            if (!STAGES.contains(previous.getNameAsString())) {
                break;
            }
            current = previous;
        }
        return null;
    }

    public static Boolean compare(BinaryExpr test, LocalDefinitions definitions) {
        Expression left = definitions.source(test.getLeft());
        if (left instanceof MethodCallExpr call) {
            RandomDraw draw = value(call);
            if (draw != null) {
                return draw.compare(test.getOperator(), test.getRight());
            }
        }
        Expression right = definitions.source(test.getRight());
        if (right instanceof MethodCallExpr call) {
            RandomDraw draw = value(call);
            if (draw != null) {
                return draw.compare(reversed(test.getOperator()), test.getLeft());
            }
        }
        return null;
    }

    public Boolean compare(Operator operator, Expression other) {
        if (same(bound, other)) {
            return switch (operator) {
                case LESS, LESS_EQUALS, NOT_EQUALS -> true;
                case GREATER, GREATER_EQUALS, EQUALS -> false;
                default -> null;
            };
        }
        if (origin == null ? IterationBounds.nonNegative(other) == 0 : same(origin, other)) {
            return switch (operator) {
                case GREATER_EQUALS -> true;
                case LESS -> false;
                default -> null;
            };
        }
        if (LocalTypes.initialExpression(bound) instanceof BinaryExpr plus && plus.getOperator() == Operator.PLUS
                && (same(plus.getLeft(), other) && IterationBounds.nonNegative(plus.getRight()) == 1
                || same(plus.getRight(), other) && IterationBounds.nonNegative(plus.getLeft()) == 1)) {
            return switch (operator) {
                case LESS_EQUALS -> true;
                case GREATER -> false;
                default -> null;
            };
        }
        return null;
    }

    public static boolean same(Expression before, Expression after) {
        Node source = LocalTypes.aliasRoot(before).orElse(null);
        if (source != null && LocalTypes.aliasRoot(after).orElse(null) == source && !ConstantValues.isReassigned(source)
                && (!(source.getParentNode().orElse(null) instanceof FieldDeclaration field) || field.isFinal())) {
            return true;
        }
        Object value = ConstantValues.evaluate(before).orElse(null);
        return value instanceof Long && value.equals(ConstantValues.evaluate(after).orElse(null));
    }

    public static Operator reversed(Operator operator) {
        return switch (operator) {
            case LESS -> Operator.GREATER;
            case LESS_EQUALS -> Operator.GREATER_EQUALS;
            case GREATER -> Operator.LESS;
            case GREATER_EQUALS -> Operator.LESS_EQUALS;
            default -> operator;
        };
    }

    public static boolean singlePass(DoStmt loop) {
        if (loop.getBody().findFirst(MethodCallExpr.class, call -> generatorMethod(call.getNameAsString())).isEmpty()) {
            return false;
        }
        return Boolean.FALSE.equals(truth(loop.getCondition(), new LocalDefinitions(loop), 0));
    }

    public static Boolean truth(Expression condition, LocalDefinitions definitions, int depth) {
        if (depth > 12) {
            return null;
        }
        Expression value = Nodes.unwrap(condition);
        if (value instanceof UnaryExpr negative && negative.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            Boolean result = truth(negative.getExpression(), definitions, depth + 1);
            return result == null ? null : !result;
        }
        if (!(value instanceof BinaryExpr test)) {
            return null;
        }
        if (test.getOperator() != Operator.AND && test.getOperator() != Operator.OR) {
            return compare(test, definitions);
        }
        boolean decisive = test.getOperator() == Operator.OR;
        Boolean left = truth(test.getLeft(), definitions, depth + 1);
        Boolean right = truth(test.getRight(), definitions, depth + 1);
        if (left != null && left == decisive || right != null && right == decisive) {
            return decisive;
        }
        return left != null && right != null ? !decisive : null;
    }
}
