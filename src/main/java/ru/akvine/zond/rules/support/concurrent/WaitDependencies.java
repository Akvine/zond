package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;

import java.util.List;
import java.util.Set;

/** От результата, которого ждут, к источникам работы. Каждое чтение локальной переменной относится к своей записи. */
public final class WaitDependencies {
    private static final Set<String> STAGES = Set.of("thenApply", "thenAccept", "thenRun", "thenCompose",
            "handle", "whenComplete", "exceptionally", "exceptionallyCompose", "copy", "minimalCompletionStage",
            "orTimeout", "completeOnTimeout", "toCompletableFuture", "toFuture");
    private static final Set<String> BOTH = Set.of("runAfterBoth", "thenCombine", "thenAcceptBoth");
    private static final Set<String> EITHER = Set.of("runAfterEither", "applyToEither", "acceptEither");

    private WaitDependencies() {
    }

    public static boolean blocking(MethodCallExpr wait) {
        if (wait.getScope().isEmpty()) {
            return false;
        }
        int count = wait.getArguments().size();
        return switch (wait.getNameAsString()) {
            case "join" -> count == 0;
            case "get" -> count == 0 || count == 2 && ConstantValues.evaluate(wait.getArgument(0))
                    .filter(Number.class::isInstance).map(Number.class::cast)
                    .map(timeout -> timeout.longValue() > 0).orElse(true);
            default -> false;
        };
    }

    public static boolean immediate(Node site, Node boundary) {
        if (CodeContexts.isDeferred(site, boundary)) {
            return false;
        }
        for (Node node = site; node != null && node != boundary; node = node.getParentNode().orElse(null)) {
            if (node instanceof LambdaExpr lambda && lambda.getParentNode().orElse(null) instanceof VariableDeclarator) {
                return false;
            }
        }
        return true;
    }

    /** Пустой список завершает путь с известной семантикой. Для других вызовов проверяем тело метода проекта. */
    public static List<Expression> sources(MethodCallExpr call) {
        String method = call.getNameAsString();
        if ((method.equals("allOf") || method.equals("anyOf")) && FutureInputs.factory(call)) {
            List<Expression> members = FutureInputs.arguments(call).orElse(List.of());
            if (method.equals("anyOf") && members.stream().anyMatch(member -> complete(member, call))) {
                return List.of();
            }
            return members;
        }
        if (call.getScope().isEmpty()) {
            return null;
        }
        Expression scope = call.getScope().get();
        String operation = method.endsWith("Async") ? method.substring(0, method.length() - 5) : method;
        if (STAGES.contains(operation)) {
            return List.of(scope);
        }
        if ((BOTH.contains(operation) || EITHER.contains(operation)) && !call.getArguments().isEmpty()) {
            Expression other = call.getArgument(0);
            if (EITHER.contains(operation) && (complete(scope, call) || complete(other, call))) {
                return List.of();
            }
            return List.of(scope, other);
        }
        return null;
    }

    public static boolean complete(Expression expression, MethodCallExpr use) {
        return CompletionGroups.at(expression, use) == CompletionGroups.State.DONE;
    }
}
