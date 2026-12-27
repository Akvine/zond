package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReactiveExecution;
import ru.akvine.zond.rules.support.ReactiveFacts;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Разворачивает фабрики и переходы между Mono и Flux, сохраняя границу новой подписки. */
public final class ReactorPath {
    private static final int MAX_LINKS = 40;
    private static final Set<String> TRANSPARENT = Set.of(
            "hide", "name", "tag", "checkpoint", "log", "contextWrite", "doOnNext", "doOnSuccess",
            "doOnTerminate", "doFinally", "doOnError", "onErrorMap", "publishOn", "subscribeOn", "metrics",
            "next", "flux", "collectList");

    private ReactorPath() {
    }

    public static List<MethodCallExpr> upstream(Review scan, Expression expression) {
        List<MethodCallExpr> steps = new ArrayList<>();
        Expression node = expression;
        for (int i = 0; node != null && i < MAX_LINKS; i++) {
            node = Nodes.unwrap(node);
            if (!(node instanceof MethodCallExpr call)) {
                if (!node.isNameExpr() && !node.isFieldAccessExpr()) {
                    break;
                }
                node = ReactiveExecution.initializer(node);
                continue;
            }
            if (Evidence.named(call, "from", "fromDirect") && call.getArguments().size() == 1
                    && ReactorSources.publisherFactory(call)) {
                node = call.getArgument(0);
                continue;
            }
            if (Evidence.named(call, "defer", "deferContextual") && ReactorSources.publisherFactory(call)) {
                Expression captured = capturedPublisher(call);
                if (captured != null) {
                    node = captured;
                    continue;
                }
            }
            if (scan.mayReturnPublisher(call) && !ReactiveFacts.operator(call) && !ReactorSources.publisherFactory(call)) {
                Expression result = ReactorSources.result(scan, call);
                if (result != null && result != node) {
                    node = result;
                    continue;
                }
            }
            steps.add(call);
            node = call.getScope().orElse(null);
        }
        return steps;
    }

    private static Expression capturedPublisher(MethodCallExpr deferred) {
        if (deferred.getArguments().size() != 1 || !(Nodes.unwrap(deferred.getArgument(0)) instanceof LambdaExpr lambda)) {
            return null;
        }
        Expression result = ReactorCallbacks.body(lambda);
        if (result == null) {
            return null;
        }
        if (result instanceof MethodCallExpr call && Evidence.named(call, "fromFuture", "fromCompletionStage")
                && !call.getArguments().isEmpty() && captured(call.getArgument(0), lambda)) {
            return result;
        }
        return captured(result, lambda) ? result : null;
    }

    private static boolean captured(Expression value, LambdaExpr lambda) {
        if (!value.isNameExpr() && !value.isFieldAccessExpr()) {
            return false;
        }
        return LocalTypes.findDeclaration(value).filter(declaration -> !Nodes.isInside(declaration, lambda)).isPresent();
    }

    public static boolean cache(MethodCallExpr step) {
        return Evidence.named(step, "cache", "share") || transformsCache(step, "transform");
    }

    public static boolean transparent(MethodCallExpr operator) {
        return TRANSPARENT.contains(operator.getNameAsString()) || ReactorCallbacks.transparent(operator)
                || transformsCache(operator, "transformDeferred");
    }

    private static boolean transformsCache(MethodCallExpr step, String name) {
        return Evidence.named(step, name) && step.getArguments().size() == 1
                && ReactorCallbacks.reference(step.getArgument(0), "cache");
    }

    public static boolean alwaysSucceeds(MethodCallExpr step) {
        return Evidence.named(step, "just", "empty", "justOrEmpty", "never") && ReactorSources.publisherFactory(step);
    }

    public static boolean permanent(Review scan, MethodCallExpr step) {
        if (Evidence.named(step, "share")) {
            return ReactorSources.stream(scan, step.getScope().orElse(null)) == ReactorSources.Stream.MONO;
        }
        if (step.getArguments().isEmpty() || transformsCache(step, "transform")) {
            return true;
        }
        if (step.getArguments().size() != 1
                || ReactorSources.stream(scan, step.getScope().orElse(null)) != ReactorSources.Stream.FLUX) {
            return false;
        }
        // cache(int history) сохраняет терминальный сигнал. Положительный TTL может истечь до повтора.
        return ConstantValues.evaluate(step.getArgument(0)).filter(Number.class::isInstance).isPresent();
    }
}
