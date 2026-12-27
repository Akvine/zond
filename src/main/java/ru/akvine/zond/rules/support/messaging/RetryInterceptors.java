package ru.akvine.zond.rules.support.messaging;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.MethodIR;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.messaging.RetryBuilderCalls.Receiver;
import ru.akvine.zond.rules.support.messaging.RetryBuilderCalls.Style;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Выбирает первый конфликт в порядке исполнения. Параметры на разных экземплярах независимы. */
public final class RetryInterceptors {
    public enum Kind {
        UNBOUNDED, CONFLICT
    }

    public record Setting(MethodCallExpr call, Receiver receiver) {
        public String name() {
            return call.getNameAsString();
        }
    }

    public record Finding(MethodCallExpr site, MethodCallExpr earlier, String reason) {
        public void report(Review scan) {
            if (scan.explainPaths() && earlier != null) {
                scan.report(site.getName(), reason, List.of(
                        scan.step(earlier.getName(), "Первая настройка этого построителя", 0),
                        scan.step(site.getName(), "Несовместимая настройка", 0)));
            } else {
                scan.reportAt(site.getName(), reason);
            }
        }
    }

    private static final String[] METHODS = {"retryOperations", "maxAttempts", "backOffOptions", "retryPolicy",
            "backOffPolicy", "setRetryPolicy", "infiniteRetry", "customPolicy"};
    private static final PerSources<RetryInterceptors> CACHE = new PerSources<>();
    private final Map<Kind, List<Finding>> findings = new EnumMap<>(Kind.class);

    private RetryInterceptors(Review scan) {
        Map<Node, List<Setting>> builders = new IdentityHashMap<>();
        scan.calls(METHODS).filter(RetryInterceptors::candidate).forEach(call ->
                RetryBuilderCalls.receiver(call).ifPresent(receiver -> builders
                        .computeIfAbsent(receiver.root(), key -> new ArrayList<>()).add(new Setting(call, receiver))));
        for (List<Setting> configuration : builders.values()) {
            configuration.sort(Comparator.comparingInt((Setting setting) ->
                            setting.call().getName().getBegin().map(position -> position.line).orElse(0))
                    .thenComparingInt(setting -> setting.call().getName().getBegin().map(position -> position.column).orElse(0)));
            inspect(configuration);
        }
    }

    private static boolean candidate(MethodCallExpr call) {
        if (call.getScope().isEmpty() || TestClasses.isInside(call)
                || call.findAncestor(MethodDeclaration.class)
                .filter(method -> ConstantValues.isUnreachable(call, method)).isPresent()) {
            return false;
        }
        int expected = switch (call.getNameAsString()) {
            case "infiniteRetry" -> 0;
            case "backOffOptions" -> 3;
            default -> 1;
        };
        return call.getArguments().size() == expected && call.getArguments().stream().noneMatch(Expression::isNullLiteralExpr);
    }

    public static void inspect(Review scan, Kind kind) {
        RetryInterceptors index = CACHE.get(scan.context().sources(), sources -> new RetryInterceptors(scan));
        for (Finding finding : index.findings.getOrDefault(kind, List.of())) {
            finding.report(scan);
        }
    }

    private void inspect(List<Setting> configuration) {
        if (configuration.getFirst().receiver().style() == Style.AMQP) {
            for (int index = 1; index < configuration.size(); index++) {
                Setting current = configuration.get(index);
                for (int previous = index - 1; previous >= 0; previous--) {
                    Setting before = configuration.get(previous);
                    if (conflict(before.name(), current.name()) && sequential(before.call(), current.call())) {
                        findings.computeIfAbsent(Kind.CONFLICT, key -> new ArrayList<>())
                                .add(new Finding(current.call(), before.call(), "После " + before.name()
                                        + "() вызов " + current.name() + "() на том же RetryInterceptorBuilder "
                                        + "может завершиться IllegalArgumentException при создании обработчика"));
                        return;
                    }
                }
            }
        }
        for (int index = 0; index < configuration.size(); index++) {
            Setting setting = configuration.get(index);
            if (RetryBuilderCalls.unbounded(setting.call()) && !overwritten(configuration, index)) {
                findings.computeIfAbsent(Kind.UNBOUNDED, key -> new ArrayList<>())
                        .add(new Finding(setting.call(), null, "При постоянной ошибке обработчик может "
                                + "не дойти до recoverer. Задержка между повторами не ограничивает их число. "
                                + "Проверьте предел попыток, общий таймаут и внешнюю отмену"));
            }
        }
    }

    private boolean overwritten(List<Setting> configuration, int index) {
        Setting item = configuration.get(index);
        if (!item.name().equals("setRetryPolicy")) {
            return false;
        }
        MethodCallExpr call = item.call();
        BlockStmt body = call.findAncestor(BlockStmt.class).orElse(null);
        if (body == null) {
            return false;
        }
        for (int step = index + 1; step < configuration.size(); step++) {
            MethodCallExpr later = configuration.get(step).call();
            if (Evidence.named(later, "setRetryPolicy") && later.findAncestor(BlockStmt.class).orElse(null) == body
                    && Evidence.before(call, later)) {
                return body.findAll(MethodCallExpr.class).stream().noneMatch(use ->
                        Evidence.between(call, use, later) && Evidence.named(use, "execute", "open")
                                && RetryBuilderCalls.receiver(use).map(Receiver::root).orElse(null) == item.receiver().root());
            }
        }
        return false;
    }

    private boolean conflict(String first, String next) {
        return switch (next) {
            case "retryOperations" -> !first.equals("retryOperations");
            case "maxAttempts" -> first.equals("retryOperations") || first.equals("retryPolicy");
            case "backOffOptions" -> first.equals("retryOperations") || first.equals("backOffPolicy");
            case "backOffPolicy" -> first.equals("retryOperations") || first.equals("backOffOptions");
            case "retryPolicy" -> true;
            default -> false;
        };
    }

    private boolean sequential(MethodCallExpr first, MethodCallExpr second) {
        if (Nodes.isInside(first, second)) {
            return true;
        }
        MethodDeclaration method = Evidence.method(first).orElse(null);
        return method != null && method.getBody().isPresent() && !Nodes.isInNestedScope(first, method)
                && Evidence.method(second).orElse(null) == method && !Nodes.isInNestedScope(second, method)
                && Evidence.before(first, second) && MethodIR.of(method.getBody().get()).visitsInOrder(first, second);
    }
}
