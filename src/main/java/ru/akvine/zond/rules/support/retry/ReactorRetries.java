package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Review;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Какая часть реактивной цепочки реально исполняется заново после ошибки. */
public final class ReactorRetries {
    public enum Kind {
        REPLAY, RECOVERED, UNLIMITED, MULTIPLIED
    }

    public record Finding(MethodCallExpr retry, MethodCallExpr cause, String detail) {
        public void report(Review scan) {
            if (scan.explainPaths() && cause != retry) {
                scan.report(retry.getName(), detail, List.of(
                        scan.step(cause, "Оператор " + cause.getNameAsString() + " расположен до повтора", 0),
                        scan.step(retry.getName(), "Повторная подписка на эту цепочку", 0)));
            } else {
                scan.reportAt(retry.getName(), detail);
            }
        }
    }

    private static final Set<String> LIMITS = Set.of(
            "timeout", "take", "takeUntilOther", "takeUntil", "takeWhile", "firstWithSignal", "firstWithValue");
    private static final PerSources<ReactorRetries> INDEX = new PerSources<>();
    private final Map<Kind, List<Finding>> findings = new EnumMap<>(Kind.class);

    private ReactorRetries(Review scan) {
        scan.calls("retry", "retryWhen").filter(call -> call.getScope().isPresent())
                .forEach(call -> check(scan, call, call.getScope().get()));
    }

    public static void inspect(Review scan, Kind kind) {
        ReactorRetries result = INDEX.get(scan.context().sources(), files -> new ReactorRetries(scan));
        for (Finding finding : result.findings.getOrDefault(kind, List.of())) {
            finding.report(scan);
        }
    }

    private void check(Review scan, MethodCallExpr retry, Expression upstream) {
        ReactorAttempts attempts = ReactorAttempts.of(retry);
        if (!attempts.repeats() || ReactorSources.stream(scan, upstream) == ReactorSources.Stream.UNKNOWN
                || LazyPipeline.insideDormantCallback(retry) || LazyPipeline.unconsumed(retry, false, 32)
                || ConstantValues.isUnreachable(retry, Nodes.enclosingCallable(retry).orElse(null))) {
            return;
        }
        MethodCallExpr shared = null;
        List<MethodCallExpr> path = ReactorPath.upstream(scan, upstream);
        for (int index = 0; index < path.size(); index++) {
            MethodCallExpr step = path.get(index);
            if (ReactorPath.alwaysSucceeds(step)) {
                return;
            }
            if (ReactorCallbacks.recovered(step)) {
                add(Kind.RECOVERED, retry, step, "Оператор " + step.getNameAsString()
                        + " уже превращает ошибку в обычное завершение. Перенесите обработку после исчерпания попыток");
                return;
            }
            if (ReactorPath.cache(step)) {
                if (shared == null && ReactorPath.permanent(scan, step)) {
                    shared = step;
                }
                continue;
            }
            if (shared != null) {
                break;
            }
            if (ReactorSources.future(scan, step) == ReactorSources.FutureSource.EXISTING) {
                shared = step;
                break;
            }
            if (Evidence.named(step, "retry", "retryWhen")) {
                ReactorAttempts inner = ReactorAttempts.of(step);
                if (inner.bounded() && attempts.bounded() && !stopped(scan, path.subList(index + 1, path.size()), true)) {
                    long first = inner.retries() + 1;
                    long second = attempts.retries() + 1;
                    BigInteger count = BigInteger.valueOf(first).multiply(BigInteger.valueOf(second));
                    add(Kind.MULTIPLIED, retry, step, "Две политики Reactor допускают до " + first
                            + " × " + second + " = " + count + " подписок на источник");
                }
                break;
            }
            if (!ReactorPath.transparent(step)) {
                break;
            }
        }
        if (shared != null) {
            String detail = ReactorPath.cache(shared)
                    ? "Повторная подписка получает сохранённую ошибку. Перенесите повтор перед " + shared.getNameAsString() + "()"
                    : "Повтор использует ту же задачу. Передайте фабрику, создающую новую задачу для каждой подписки";
            add(Kind.REPLAY, retry, shared, detail);
        }
        if (attempts.unlimited() && !limitedDownstream(retry)) {
            add(Kind.UNLIMITED, retry, retry, "При быстрой ошибке новый запрос может начаться немедленно. "
                    + "Ограничьте число повторов и задайте задержку или общий дедлайн");
        }
    }

    private boolean limitedDownstream(MethodCallExpr retry) {
        Expression current = retry;
        for (int i = 0; i < 32; i++) {
            Node parent = current.getParentNode().orElse(null);
            if (!(parent instanceof MethodCallExpr next) || next.getScope().orElse(null) != current) {
                break;
            }
            if (LIMITS.contains(next.getNameAsString())) {
                return true;
            }
            current = next;
        }
        return false;
    }

    public static boolean masksFailure(Review scan, Expression upstream) {
        return stopped(scan, ReactorPath.upstream(scan, upstream), false);
    }

    private static boolean stopped(Review scan, List<MethodCallExpr> path, boolean checkCache) {
        for (MethodCallExpr operator : path) {
            if (ReactorCallbacks.recovered(operator) || ReactorPath.alwaysSucceeds(operator)) {
                return true;
            }
            if (ReactorPath.cache(operator)) {
                if (checkCache && ReactorPath.permanent(scan, operator)) {
                    return true;
                }
                continue;
            }
            if (checkCache && ReactorSources.future(scan, operator) == ReactorSources.FutureSource.EXISTING) {
                return true;
            }
            if (!ReactorPath.transparent(operator) && !Evidence.named(operator, "retry", "retryWhen")) {
                break;
            }
        }
        return false;
    }

    private void add(Kind kind, MethodCallExpr retry, MethodCallExpr cause, String detail) {
        findings.computeIfAbsent(kind, key -> new ArrayList<>()).add(new Finding(retry, cause, detail));
    }
}
