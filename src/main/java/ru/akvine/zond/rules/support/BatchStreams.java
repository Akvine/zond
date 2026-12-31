package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;

import java.util.Set;

/** Преобразование пачки в список ключей. limit, filter и flatMap могут отбросить элементы. */
public final class BatchStreams {
    private static final Set<String> STAGES = Set.of("distinct", "sorted", "parallel", "sequential", "unordered", "boxed");
    private static final Set<String> TERMINALS = Set.of("toList", "toUnmodifiableList", "toSet", "toUnmodifiableSet");

    private BatchStreams() {
    }

    public static BatchArgument.Transfer materialization(Expression input) {
        if (!(input instanceof MethodCallExpr call) || !collects(call) || call.getScope().isEmpty()) {
            return null;
        }
        Expression current = Nodes.unwrap(call.getScope().get());
        for (int step = 0; step < 12 && current instanceof MethodCallExpr stage && stage.getScope().isPresent(); step++) {
            String method = stage.getNameAsString();
            Expression previous = Nodes.unwrap(stage.getScope().get());
            if (method.equals("stream") || method.equals("parallelStream")) {
                return stage.getArguments().isEmpty() ? new BatchArgument.Transfer(previous, true) : null;
            }
            if (!STAGES.contains(method) && !projection(stage)) {
                break;
            }
            current = previous;
        }
        return null;
    }

    public static boolean collects(MethodCallExpr call) {
        if (call.getNameAsString().equals("toList")) {
            return call.getArguments().isEmpty();
        }
        return call.getNameAsString().equals("collect") && call.getArguments().size() == 1
                && call.getArgument(0) instanceof MethodCallExpr factory && TERMINALS.contains(factory.getNameAsString())
                && LibrarySymbols.on(factory, "java.util.stream.Collectors");
    }

    public static boolean projection(MethodCallExpr operation) {
        if (!Evidence.named(operation, "map", "mapToObj", "mapToInt", "mapToLong", "mapToDouble")
                || operation.getArguments().size() != 1) {
            return false;
        }
        Expression function = Nodes.unwrap(operation.getArgument(0));
        if (function instanceof MethodReferenceExpr reference) {
            return reference.getScope().isTypeExpr() && MethodReferences.receiverName(reference).isEmpty()
                    && (reference.getIdentifier().startsWith("get") || Set.of("valueOf", "id", "key", "toString",
                    "longValue", "intValue").contains(reference.getIdentifier()));
        }
        if (function instanceof LambdaExpr lambda && lambda.getParameters().size() == 1) {
            Expression result = IterationMemo.result(lambda);
            if (result == null) {
                return false;
            }
            if (result instanceof MethodCallExpr call && call.getArguments().isEmpty() && call.getScope().isPresent()) {
                result = call.getScope().get();
            } else if (result.isFieldAccessExpr()) {
                result = result.asFieldAccessExpr().getScope();
            }
            return LocalTypes.findDeclaration(result).orElse(null) == lambda.getParameter(0);
        }
        return function instanceof MethodCallExpr identity && identity.getNameAsString().equals("identity")
                && LibrarySymbols.on(identity, "java.util.function.Function");
    }
}
