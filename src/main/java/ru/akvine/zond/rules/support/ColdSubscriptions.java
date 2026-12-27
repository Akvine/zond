package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import ru.akvine.zond.rules.support.retry.ReactorAttempts;
import ru.akvine.zond.rules.support.retry.ReactorPath;
import ru.akvine.zond.rules.support.retry.ReactorRetries;
import ru.akvine.zond.rules.support.retry.ReactorSources;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Сопоставляет подписки с экземпляром операции и с общими для них кэширующими операторами. */
public final class ColdSubscriptions {
    public record Subscription(MethodCallExpr terminal, MethodCallExpr source, List<MethodCallExpr> caches) {
        public boolean sharesCache(Subscription other) {
            for (MethodCallExpr cache : caches) {
                if (other.caches.stream().anyMatch(candidate -> candidate == cache)) {
                    return true;
                }
            }
            return false;
        }
    }

    private final Map<MethodCallExpr, MethodCallExpr> repeated = new IdentityHashMap<>();
    private final Review scan;
    private final Map<MethodCallExpr, List<Subscription>> previous = new IdentityHashMap<>();

    public ColdSubscriptions(Review scan) {
        this.scan = scan;
    }

    public void inspect() {
        scan.calls("subscribe", "subscribeWith", "block", "blockLast", "blockFirst", "blockOptional", "toFuture")
                .map(this::trace)
                .filter(subscription -> subscription != null)
                .sorted(Comparator.comparingInt((Subscription s) -> s.terminal().getBegin().map(p -> p.line).orElse(0))
                        .thenComparingInt(s -> s.terminal().getBegin().map(p -> p.column).orElse(0)))
                .forEach(this::subscribe);
        scan.calls("retry", "retryWhen", "repeat", "repeatWhen", "repeatWhenEmpty")
                .filter(ColdSubscriptions::canRepeat)
                .forEach(this::resubscribe);
    }

    public Subscription trace(MethodCallExpr terminal) {
        if (terminal.getScope().isEmpty() || LazyPipeline.insideDormantCallback(terminal)) {
            return null;
        }
        List<MethodCallExpr> caches = new ArrayList<>();
        for (MethodCallExpr step : ReactorPath.upstream(scan, terminal.getScope().get())) {
            if (ReactorPath.cache(step)) {
                if (ReactorSources.shared(scan, step) || Evidence.named(step, "transform")) {
                    caches.add(step);
                }
            } else if (Evidence.named(step, "fromFuture", "fromCompletionStage")) {
                if (ReactorSources.future(scan, step) == ReactorSources.FutureSource.FACTORY) {
                    return new Subscription(terminal, step, List.copyOf(caches));
                }
                return null;
            } else if (Evidence.named(step, "flatMap", "flatMapMany", "concatMap", "switchMap", "delayUntil")) {
                MethodCallExpr write = nestedWrite(step);
                if (write != null && ReactiveFacts.onPublisher(scan, step)) {
                    return new Subscription(terminal, write, List.copyOf(caches));
                }
            } else if (!ReactiveFacts.operator(step) && !ReactorPath.transparent(step)) {
                if (ReactiveFacts.source(scan, step) && !Evidence.named(step, "just", "empty", "error", "range", "fromIterable")) {
                    return new Subscription(terminal, step, List.copyOf(caches));
                }
                return null;
            }
        }
        return null;
    }

    /** Кэш до flatMap не защищает запись внутри него. Новый кэш в теле лямбды тоже создаётся при каждом вызове. */
    public MethodCallExpr nestedWrite(MethodCallExpr operator) {
        if (operator.getArguments().isEmpty()) {
            return null;
        }
        Expression callback = Nodes.unwrap(operator.getArgument(0));
        if (callback instanceof MethodReferenceExpr reference && ReactiveFacts.reactiveWrite(scan, reference)) {
            return operator;
        }
        if (!(callback instanceof LambdaExpr lambda)) {
            return null;
        }
        Expression result = TaskInterleavings.composedStage(lambda).orElse(null);
        for (MethodCallExpr operation : ReactiveExecution.upstream(result)) {
            if (ReactorSources.shared(scan, operation) && !Nodes.isInside(operation, lambda)) {
                return null;
            }
            if (ReactiveFacts.reactiveWrite(scan, operation)) {
                return operation;
            }
            if (!ReactiveFacts.operator(operation)) {
                return null;
            }
        }
        return null;
    }

    public void subscribe(Subscription subscription) {
        MethodCallExpr terminal = subscription.terminal();
        MethodCallExpr source = subscription.source();
        List<Subscription> earlier = previous.computeIfAbsent(source, ignored -> new ArrayList<>());
        for (int i = earlier.size() - 1; i >= 0; i--) {
            Subscription candidate = earlier.get(i);
            if (!candidate.sharesCache(subscription) && ordered(candidate.terminal(), terminal)) {
                report(subscription, candidate.terminal(), "Повторная подписка");
                earlier.add(subscription);
                return;
            }
        }
        earlier.add(subscription);
        Node loop = Loops.enclosingIteration(terminal).orElse(null);
        if (loop != null && !Nodes.isInside(source, loop) && !Loops.endsIteration(terminal)
                && subscription.caches().stream().allMatch(cache -> Nodes.isInside(cache, loop))) {
            report(subscription, source, "Подписка на каждой итерации");
        }
    }

    public void resubscribe(MethodCallExpr operator) {
        Subscription subscription = trace(operator);
        if (subscription == null || !subscription.caches().isEmpty() || LazyPipeline.unconsumed(operator, false, 32)) {
            return;
        }
        boolean retry = Evidence.named(operator, "retry", "retryWhen");
        if (retry && operator.getScope().filter(scope -> ReactorRetries.masksFailure(scan, scope)).isPresent()) {
            return;
        }
        MethodCallExpr prior = repeated.put(subscription.source(), operator);
        if (prior != null && (includes(operator, prior) || includes(prior, operator))) {
            return;
        }
        String reason = retry ? "после ошибки" : "после завершения";
        report(subscription, subscription.source(), operator.getNameAsString() + "() " + reason);
    }

    private boolean includes(MethodCallExpr outer, MethodCallExpr inner) {
        return outer.getScope().stream().flatMap(scope -> ReactiveExecution.upstream(scope).stream())
                .anyMatch(stage -> stage == inner);
    }

    public void report(Subscription subscription, Node first, String reason) {
        String message = reason + " может заново выполнить " + subscription.source().getNameAsString()
                + "(). Проверьте, допустимо ли повторение операции.";
        if (scan.explainPaths()) {
            scan.report(subscription.terminal(), message, List.of(
                    scan.step(first, "Первая подписка на " + subscription.source().getNameAsString() + "()", 0),
                    scan.step(subscription.terminal(), reason, 0)));
        } else {
            scan.report(subscription.terminal(), message);
        }
    }

    public static boolean canRepeat(MethodCallExpr operator) {
        if (Evidence.named(operator, "retry", "retryWhen") && ReactorAttempts.of(operator).retries() == 0) {
            return false;
        }
        if (operator.getArguments().isEmpty()) {
            return true;
        }
        Expression count = Nodes.unwrap(operator.getArgument(0));
        if (count instanceof MethodCallExpr factory && Evidence.named(factory, "max", "maxInARow", "fixedDelay", "backoff")
                && !factory.getArguments().isEmpty()) {
            count = factory.getArgument(0);
        }
        if (count instanceof LambdaExpr lambda && lambda.getExpressionBody().isPresent()) {
            count = lambda.getExpressionBody().get();
        }
        Object value = ConstantValues.evaluate(count).orElse(null);
        return !Boolean.FALSE.equals(value) && (!(value instanceof Number limit) || limit.longValue() > 0);
    }

    public static boolean ordered(MethodCallExpr first, MethodCallExpr next) {
        MethodDeclaration owner = Evidence.method(first).orElse(null);
        LambdaExpr callback = first.findAncestor(LambdaExpr.class).orElse(null);
        if (owner == null || Evidence.method(next).orElse(null) != owner || next.findAncestor(LambdaExpr.class).orElse(null) != callback
                || !Evidence.before(first, next)) {
            return false;
        }
        BlockStmt body = callback == null ? owner.getBody().orElse(null)
                : callback.getBody().isBlockStmt() ? callback.getBody().asBlockStmt() : null;
        return body != null && MethodIR.of(body).visitsInOrder(first, next);
    }
}
