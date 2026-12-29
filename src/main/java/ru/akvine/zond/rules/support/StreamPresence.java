package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.Set;

/** Переносит доказательство существования элемента только по операциям, сохраняющим непустоту. */
public final class StreamPresence {
    private static final Set<String> TERMINALS = Set.of("min", "max", "findFirst", "findAny", "average", "reduce");
    private static final Set<String> PRESERVING = Set.of("map", "mapToInt", "mapToLong", "mapToDouble", "mapToObj",
            "boxed", "sorted", "distinct", "peek", "parallel", "sequential", "unordered", "asLongStream", "asDoubleStream");
    private static final Set<String> REORDER = Set.of("parallel", "sequential", "unordered", "sorted");
    private static final String PLACEHOLDER = "__zond_lambda_value";
    private static final int LIMIT = 32;

    private StreamPresence() {
    }

    public static boolean proven(Expression scope) {
        if (!(scope instanceof MethodCallExpr terminal) || !TERMINALS.contains(terminal.getNameAsString())) {
            return false;
        }
        Expression current = terminal.getScope().map(Nodes::unwrap).orElse(null);
        Expression predicate = null;
        long needed = 1;
        for (int step = 0; step < LIMIT && current instanceof MethodCallExpr call; step++) {
            String name = call.getNameAsString();
            if (StreamCardinality.factory(call)) {
                return predicate == null && StreamCardinality.atLeast(call, needed);
            }
            if ((name.equals("stream") || name.equals("parallelStream")) && call.getScope().isPresent()) {
                CollectionPresence input = new CollectionPresence(Nodes.unwrap(call.getScope().get()), terminal);
                return predicate == null ? StreamCardinality.collection(input, needed)
                        : needed == 1 && matched(input, predicate);
            }
            if ((name.equals("skip") || name.equals("limit")) && call.getArguments().size() == 1 && predicate == null) {
                Long count = ConstantOperations.number(call.getArgument(0));
                if (count == null || count < 0) {
                    return false;
                }
                if (name.equals("skip")) {
                    if (count > Long.MAX_VALUE - needed) {
                        return false;
                    }
                    needed += count;
                } else if (count < needed) {
                    return false;
                }
            } else if (name.equals("distinct") && needed > 1) {
                return false;
            } else if (name.equals("filter") && call.getArguments().size() == 1 && predicate == null) {
                predicate = Nodes.unwrap(call.getArgument(0));
            } else if (!PRESERVING.contains(name) || predicate != null && !REORDER.contains(name)) {
                return false;
            }
            current = call.getScope().map(Nodes::unwrap).orElse(null);
        }
        return false;
    }

    public static boolean matched(CollectionPresence input, Expression filter) {
        return Guards.guardedByBranch(input.use(), (check, truth) ->
                check instanceof MethodCallExpr match && match.getArguments().size() == 1
                        && match.getNameAsString().equals(truth ? "anyMatch" : "noneMatch")
                        && match.getScope().orElse(null) instanceof MethodCallExpr stream
                        && (stream.getNameAsString().equals("stream") || stream.getNameAsString().equals("parallelStream"))
                        && stream.getScope().filter(scope -> input.unchanged(scope, match, true)).isPresent()
                        && samePredicate(match.getArgument(0), filter));
    }

    public static boolean samePredicate(Expression left, Expression right) {
        if (left instanceof NameExpr name && right instanceof NameExpr use) {
            return AssertedValues.sameValue(name, use);
        }
        if (left.isMethodReferenceExpr() || right.isMethodReferenceExpr()) {
            return left.equals(right);
        }
        if (!(left instanceof LambdaExpr first) || !(right instanceof LambdaExpr second)
                || first.getParameters().size() != 1 || second.getParameters().size() != 1
                || first.getExpressionBody().isEmpty() || second.getExpressionBody().isEmpty()) {
            return false;
        }
        Expression before = renamed(first);
        Expression after = renamed(second);
        return before != null && before.equals(after);
    }

    /** Сравниваем узлы, оставляя литералы и части имён полей нетронутыми. */
    public static Expression renamed(LambdaExpr lambda) {
        String parameter = lambda.getParameter(0).getNameAsString();
        Expression result = Nodes.unwrap(lambda.getExpressionBody().orElseThrow()).clone();
        if (result.findFirst(LambdaExpr.class).isPresent()) {
            return null;
        }
        for (NameExpr name : result.findAll(NameExpr.class)) {
            if (name.getNameAsString().equals(PLACEHOLDER)) {
                return null;
            }
            if (name.getNameAsString().equals(parameter)) {
                name.setName(PLACEHOLDER);
            }
        }
        return result;
    }
}
