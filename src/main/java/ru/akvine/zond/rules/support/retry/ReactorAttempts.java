package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.ReactiveExecution;

import java.util.Set;

/** В Reactor число повторов не включает первую подписку. -1 означает неизвестную границу. */
public record ReactorAttempts(long retries, boolean immediate, boolean restricted) {
    private static final ReactorAttempts UNKNOWN = new ReactorAttempts(-1, false, false);
    private static final Set<String> CUSTOM_DELAY = Set.of("doBeforeRetryAsync", "doAfterRetryAsync");
    private static final Set<String> CONDITIONS = Set.of("filter", "modifyErrorFilter", "transientErrors");

    public static ReactorAttempts of(MethodCallExpr operator) {
        if (Evidence.named(operator, "retry")) {
            long limit = operator.getArguments().isEmpty() ? Long.MAX_VALUE : number(operator.getArgument(0));
            return new ReactorAttempts(limit, true, false);
        }
        if (!Evidence.named(operator, "retryWhen") || operator.getArguments().size() != 1) {
            return UNKNOWN;
        }
        boolean immediate = true;
        boolean restricted = false;
        Long override = null;
        for (MethodCallExpr step : ReactiveExecution.upstream(operator.getArgument(0))) {
            String name = step.getNameAsString();
            if (name.equals("maxAttempts") && override == null && !step.getArguments().isEmpty()) {
                override = number(step.getArgument(0));
            }
            if (CUSTOM_DELAY.contains(name)) {
                immediate = false;
            }
            if (CONDITIONS.contains(name)) {
                restricted = true;
            }
            if (!ReactorSources.factory(step, "reactor.util.retry.Retry")) {
                continue;
            }
            if (name.equals("indefinitely")) {
                return new ReactorAttempts(override == null ? Long.MAX_VALUE : override, immediate, restricted);
            }
            if (Evidence.named(step, "max", "maxInARow", "backoff", "fixedDelay") && !step.getArguments().isEmpty()) {
                long count = override == null ? number(step.getArgument(0)) : override;
                return new ReactorAttempts(count, immediate && Evidence.named(step, "max", "maxInARow"),
                        restricted || name.equals("maxInARow"));
            }
            return UNKNOWN;
        }
        return UNKNOWN;
    }

    private static long number(Expression expression) {
        return ConstantValues.evaluate(expression).filter(Number.class::isInstance)
                .map(Number.class::cast).map(Number::longValue).orElse(-1L);
    }

    public boolean repeats() {
        return retries > 0;
    }

    public boolean unlimited() {
        return retries == Long.MAX_VALUE && immediate && !restricted;
    }

    public boolean bounded() {
        return retries > 0 && retries < Long.MAX_VALUE && !restricted;
    }
}
