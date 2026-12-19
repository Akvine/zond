package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;

/** Один проход по методам для связанных проверок. Кэш ограничен набором исходных файлов. */
public final class EnterpriseAnalysis {
    public enum Kind {
        EXACT_DECIMAL_ARITHMETIC,
        REVERSED_TIME_INTERVAL,
        MISSING_REACTOR_CONTEXT,
        EARLY_MESSAGE_ACKNOWLEDGEMENT,
        INDEPENDENT_TRANSACTION_COMMIT,
        RECURSIVE_SPRING_EVENT,
        REDELIVERY_AFTER_WRITE
    }

    private record Issue(Kind kind, Node site, String message) {}

    private record Publication(String event, MethodCallExpr site) {}

    private static final PerSources<List<Issue>> CACHE = new PerSources<>();
    private static final Set<String> LISTENERS = Set.of("KafkaListener", "RabbitListener", "KafkaHandler", "RabbitHandler");
    private final Map<String, List<Publication>> events = new TreeMap<>();
    private final List<Issue> issues = new ArrayList<>();
    private final Review scan;

    private EnterpriseAnalysis(Review scan) {
        this.scan = scan;
    }

    public static void inspect(Review scan, Kind kind) {
        if (kind == Kind.INDEPENDENT_TRANSACTION_COMMIT) {
            new IndependentWrites(scan).inspect();
            return;
        }
        List<EnterpriseAnalysis.Issue> issues = CACHE.get(scan.context().sources(), files -> {
            EnterpriseAnalysis engine = new EnterpriseAnalysis(scan);
            scan.methods().filter(m -> m.getBody().isPresent()).forEach(engine::visit);
            engine.cycles();
            return List.copyOf(engine.issues);
        });
        SpringConditions conditions = SpringConditions.of(scan.context());
        for (Issue issue : issues) {
            if (issue.kind == kind && (kind != Kind.EARLY_MESSAGE_ACKNOWLEDGEMENT
                    && kind != Kind.REDELIVERY_AFTER_WRITE || activeListener(issue.site, conditions))) {
                scan.report(issue.site, issue.message);
            }
        }
    }

    public static boolean activeListener(Node site, SpringConditions conditions) {
        return site.findAncestor(MethodDeclaration.class)
                .filter(method -> conditions.match(method) == SpringConditions.Match.NO).isEmpty()
                && site.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(owner -> conditions.match(owner) == SpringConditions.Match.NO).isEmpty();
    }

    private void visit(MethodDeclaration m) {
        List<MethodCallExpr> calls = inside(m).toList();
        for (MethodCallExpr c : calls) {
            switch (c.getNameAsString()) {
                case "divide", "setScale" -> {
                    ConstantOperations.Exact result = ConstantOperations.exact(c);
                    if (result == ConstantOperations.Exact.ZERO_DIVISOR
                            || result == ConstantOperations.Exact.ROUNDING) {
                        issues.add(new Issue(
                                Kind.EXACT_DECIMAL_ARITHMETIC,
                                c,
                                result == ConstantOperations.Exact.ZERO_DIVISOR
                                        ? "Делитель BigDecimal равен нулю"
                                        : "Для результата требуется округление, но операция его запрещает"));
                    }
                }
                case "datesUntil", "between" -> {
                    if (ConstantOperations.reversed(c)) {
                        issues.add(new Issue(Kind.REVERSED_TIME_INTERVAL, c, "Конец интервала предшествует началу"));
                    }
                }
                case "deferContextual" -> context(c);
                default -> {}
            }
        }
        if (Annotations.hasAny(m, LISTENERS)) {
            messages(m, calls);
        }
        if (Annotations.has(m, "EventListener")
                && !TransactionScopes.isAsync(m)
                && m.getParameters().size() == 1
                && annotation(m, "EventListener", "condition").isBlank()
                && annotation(m, "EventListener", "classes").isBlank()
                && annotation(m, "EventListener", "value").isBlank()) {
            publications(m, m.getParameter(0).getTypeAsString(), 0, Collections.newSetFromMap(new IdentityHashMap<>()));
        }
    }

    private void context(MethodCallExpr source) {
        if (!Set.of("Mono", "Flux").contains(receiver(source))
                || source.getArguments().size() != 1
                || !(source.getArgument(0) instanceof LambdaExpr lambda)
                || lambda.getParameters().size() != 1) {
            return;
        }
        String ctx = lambda.getParameter(0).getNameAsString();
        MethodCallExpr current = source;
        for (int i = 0;
                i < 16
                        && current.getParentNode().orElse(null) instanceof MethodCallExpr next
                        && next.getScope().orElse(null) == current;
                i++, current = next) {
            if (!named(next, "contextWrite")) {
                continue;
            }
            if (next.getArguments().size() != 1
                    || !(next.getArgument(0) instanceof LambdaExpr write)
                    || write.getParameters().size() != 1
                    || !(write.getExpressionBody().orElse(null) instanceof MethodCallExpr change)) {
                return;
            }
            boolean cleared = named(change, "empty") && receiver(change).equals("Context");
            boolean deleted = named(change, "delete")
                    && receiver(change).equals(write.getParameter(0).getNameAsString())
                    && change.getArguments().size() == 1
                    && change.getArgument(0).isStringLiteralExpr();
            if (cleared || deleted) {
                inside(lambda)
                        .filter(get -> named(get, "get")
                                && receiver(get).equals(ctx)
                                && get.getArguments().size() == 1
                                && get.getArgument(0).isStringLiteralExpr()
                                && get.findAncestor(LambdaExpr.class).orElse(null) == lambda
                                && (cleared || get.getArgument(0).equals(change.getArgument(0)))
                                && get.findAncestor(ConditionalExpr.class).isEmpty()
                                && get.findAncestor(IfStmt.class).isEmpty()
                                && get.findAncestor(TryStmt.class).isEmpty())
                        .forEach(get -> issues.add(new Issue(
                                Kind.MISSING_REACTOR_CONTEXT,
                                get,
                                "contextWrite удаляет ключ " + get.getArgument(0) + " до выполнения deferContextual")));
            }
            return;
        }
    }

    public void messages(MethodDeclaration listener, List<MethodCallExpr> calls) {
        List<DeliverySteps.Step> steps = new DeliverySteps(scan, listener).collect(calls);
        for (DeliverySteps.Step ack : steps) {
            if (ack.action() == DeliverySteps.Action.WRITE) {
                continue;
            }
            for (DeliverySteps.Step write : steps) {
                if (write.action() != DeliverySteps.Action.WRITE) {
                    continue;
                }
                if (ack.action() == DeliverySteps.Action.ACCEPT && DeliverySteps.precedes(ack, write)) {
                    issues.add(new Issue(Kind.EARLY_MESSAGE_ACKNOWLEDGEMENT, ack.site(),
                            "Ошибка в " + write.operation().getNameAsString()
                                    + " произойдёт уже после подтверждения сообщения"));
                    break;
                }
                if (ack.action() == DeliverySteps.Action.REQUEUE && DeliverySteps.precedes(write, ack)
                        && !DeliverySteps.guarded(listener, calls, write)) {
                    issues.add(new Issue(Kind.REDELIVERY_AFTER_WRITE, ack.site(),
                            "При повторной доставке может повториться " + write.operation().getNameAsString()));
                    break;
                }
            }
        }
    }

    private void publications(MethodDeclaration m, String event, int depth, Set<MethodDeclaration> seen) {
        if (depth > 4 || seen.size() >= 64 || !seen.add(m)) {
            return;
        }
        for (MethodCallExpr call : inside(m).toList()) {
            if (CodeContexts.isDeferred(call)
                    || call.findAncestor(IfStmt.class).isPresent()
                    || call.findAncestor(ConditionalExpr.class).isPresent()) {
                continue;
            }
            if (named(call, "publishEvent")
                    && Set.of("ApplicationEventPublisher", "ApplicationContext").contains(receiverType(call))
                    && call.getArguments().size() == 1
                    && call.getArgument(0) instanceof ObjectCreationExpr value) {
                events.computeIfAbsent(event, k -> new ArrayList<>())
                        .add(new Publication(value.getTypeAsString(), call));
            } else {
                target(scan, call)
                        .filter(t -> !TransactionScopes.isAsync(t))
                        .ifPresent(t -> publications(t, event, depth + 1, seen));
            }
        }
    }

    private void cycles() {
        for (DependencyCycles.Cycle<String, EnterpriseAnalysis.Publication> cycle :
                DependencyCycles.find(events, Publication::event, Publication::site, 1)) {
            issues.add(new Issue(
                    Kind.RECURSIVE_SPRING_EVENT,
                    cycle.last().site,
                    "Синхронные слушатели образуют цикл " + String.join(" → ", cycle.path())));
        }
    }
}
