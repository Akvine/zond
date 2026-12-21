package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;

/** Внешний цикл разбиения на пачки. Внутренние циклы и запросы с другими аргументами проверяются. */
public final class DatabasePartitions {
    private DatabasePartitions() {
    }

    public static boolean bindsChunk(MethodCallExpr call) {
        if (!(Loops.enclosingIteration(call).orElse(null) instanceof ForStmt loop)
                || !DatabaseIterations.partitioned(loop)) {
            return false;
        }
        for (ForEachStmt binding : call.findAll(ForEachStmt.class)) {
            if (binding.getIterable() instanceof NameExpr name && LocalTypes.stableLocal(name)
                    .filter(variable -> Nodes.isInside(variable, loop))
                    .flatMap(VariableDeclarator::getInitializer)
                    .filter(value -> value instanceof MethodCallExpr part && part.getNameAsString().equals("subList"))
                    .isPresent()) {
                return true;
            }
        }
        return false;
    }

    public static boolean consumesBatch(MethodReferenceExpr reference) {
        return MethodReferences.perElementOperation(reference)
                .filter(call -> !CodeContexts.isRepeatedOverData(call))
                .flatMap(MethodCallExpr::getScope)
                .filter(DatabasePartitions::partitioned).isPresent();
    }

    public static boolean consumesBatch(MethodCallExpr call) {
        if (call.getArguments().isEmpty()) {
            return false;
        }
        Node iteration = Loops.enclosingIteration(call).orElse(null);
        if (iteration instanceof LambdaExpr lambda && lambda.getParameters().size() == 1
                && lambda.getParentNode().orElse(null) instanceof MethodCallExpr operation) {
            return takes(call, lambda.getParameter(0)) && operation.getScope().filter(DatabasePartitions::partitioned).isPresent()
                    && !CodeContexts.isRepeatedOverData(operation);
        }
        return iteration instanceof ForEachStmt loop && takes(call, loop.getVariable().getVariable(0))
                && partitioned(loop.getIterable()) && !CodeContexts.isRepeatedOverData(loop);
    }

    private static boolean takes(MethodCallExpr call, Node batch) {
        return call.getArguments().stream().map(Nodes::unwrap).filter(Expression::isNameExpr)
                .anyMatch(argument -> LocalTypes.findDeclaration(argument).orElse(null) == batch);
    }

    private static boolean partitioned(Expression source) {
        Expression value = Nodes.unwrap(source);
        if (value.isNameExpr()) {
            value = LocalTypes.stableLocal(value).flatMap(VariableDeclarator::getInitializer).orElse(null);
        }
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        if (call.getNameAsString().equals("stream") && call.getArguments().isEmpty()
                && call.getScope().orElse(null) instanceof MethodCallExpr origin) {
            call = origin;
        }
        return call.getNameAsString().equals("partition") && call.getArguments().size() == 2
                && (MethodCalls.isStaticCallOn(call, "com.google.common.collect.Lists")
                || MethodCalls.isStaticCallOn(call, "org.apache.commons.collections4.ListUtils"))
                && IterationBounds.nonNegative(call.getArgument(1)) > 1;
    }
}
