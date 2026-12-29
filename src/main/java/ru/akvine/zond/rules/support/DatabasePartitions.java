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

import java.util.Set;
import java.util.function.Predicate;

/** Внешний цикл разбиения на пачки. Внутренние циклы и запросы с другими аргументами проверяются. */
public final class DatabasePartitions {
    private static final Set<String> SAME_ELEMENTS = Set.of("stream", "parallelStream", "parallel", "sequential", "unordered");
    private static final int MAX_STEPS = 12;

    private DatabasePartitions() {
    }

    public static boolean bindsChunk(MethodCallExpr call) {
        if (!(Loops.enclosingIteration(call).orElse(null) instanceof ForStmt loop)
                || !DatabaseIterations.partitioned(loop)) {
            return false;
        }
        BatchSlice slice = BatchSlice.of(loop).orElseThrow();
        for (ForEachStmt binding : call.findAll(ForEachStmt.class)) {
            if (BatchArgument.matches(binding.getIterable(), value -> value instanceof MethodCallExpr part
                    && Nodes.isInside(part, loop) && slice.matches(part))) {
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
        Predicate<Expression> source = sourceOf(call);
        return source != null && call.getArguments().stream().anyMatch(argument -> BatchArgument.matches(argument, source));
    }

    public static Predicate<Expression> sourceOf(MethodCallExpr call) {
        Node iteration = Loops.enclosingIteration(call).orElse(null);
        if (iteration == null || CodeContexts.isRepeatedOverData(iteration)) {
            return null;
        }
        if (iteration instanceof LambdaExpr lambda && lambda.getParameters().size() == 1
                && lambda.getParentNode().orElse(null) instanceof MethodCallExpr operation
                && operation.getScope().filter(DatabasePartitions::partitioned).isPresent()) {
            return value -> isElement(value, lambda.getParameter(0));
        }
        if (iteration instanceof ForEachStmt loop && partitioned(loop.getIterable())) {
            return value -> isElement(value, loop.getVariable().getVariable(0));
        }
        if (iteration instanceof ForStmt loop) {
            BatchSlice slice = BatchSlice.of(loop).filter(BatchSlice::multiple).orElse(null);
            if (slice != null) {
                return value -> value instanceof MethodCallExpr part && Nodes.isInside(part, loop) && slice.matches(part);
            }
        }
        return null;
    }

    public static boolean isElement(Expression value, Node element) {
        return value instanceof NameExpr && LocalTypes.findDeclaration(value).orElse(null) == element
                && !ConstantValues.isReassigned(element);
    }

    public static boolean partitioned(Expression source) {
        Expression value = Nodes.unwrap(source);
        for (int step = 0; step < MAX_STEPS; step++) {
            if (value instanceof MethodCallExpr call) {
                if (call.getArguments().isEmpty() && SAME_ELEMENTS.contains(call.getNameAsString())) {
                    value = call.getScope().map(Nodes::unwrap).orElse(null);
                    continue;
                }
                return call.getNameAsString().equals("partition") && call.getArguments().size() == 2
                        && (MethodCalls.isStaticCallOn(call, "com.google.common.collect.Lists")
                        || MethodCalls.isStaticCallOn(call, "org.apache.commons.collections4.ListUtils"))
                        && IterationBounds.nonNegative(call.getArgument(1)) > 1;
            }
            if (!(value instanceof NameExpr)) {
                return false;
            }
            value = LocalTypes.stableLocal(value).flatMap(VariableDeclarator::getInitializer)
                    .map(Nodes::unwrap).orElse(null);
        }
        return false;
    }
}
