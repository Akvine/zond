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
    private static final Set<String> LISTENERS = Set.of("KafkaListener", "RabbitListener");
    private static final Set<String> UNCHECKED = Set.of(
            "RuntimeException",
            "IllegalStateException",
            "IllegalArgumentException",
            "NullPointerException",
            "UnsupportedOperationException",
            "ArithmeticException");
    private final Map<String, List<Publication>> events = new TreeMap<>();
    private final List<Issue> issues = new ArrayList<>();
    private final Review scan;

    private EnterpriseAnalysis(Review scan) {
        this.scan = scan;
    }

    public static void inspect(Review scan, Kind kind) {
        List<EnterpriseAnalysis.Issue> issues = CACHE.get(scan.context().sources(), files -> {
            EnterpriseAnalysis engine = new EnterpriseAnalysis(scan);
            scan.methods().filter(m -> m.getBody().isPresent()).forEach(engine::visit);
            engine.cycles();
            return List.copyOf(engine.issues);
        });
        for (Issue issue : issues) {
            if (issue.kind == kind) {
                scan.report(issue.site, issue.message);
            }
        }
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
        if (TransactionalAnnotations.isPresent(m)
                || !m.getAnnotations().isEmpty()
                || m.getParentNode()
                        .filter(n ->
                                n instanceof ClassOrInterfaceDeclaration t && TransactionalAnnotations.isPresent(t))
                        .isPresent()) {
            transactions(m, calls);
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

    private void messages(MethodDeclaration m, List<MethodCallExpr> calls) {
        boolean idempotent = Annotations.has(m, "Idempotent")
                || calls.stream().anyMatch(c -> named(c, "putIfAbsent", "saveIfAbsent", "existsById", "setIfAbsent"));
        List<MethodCallExpr> writes = calls.stream()
                .filter(c -> !CodeContexts.isDeferred(c))
                .filter(c -> Evidence.writes(c)
                        || named(c, "charge", "debit", "send", "convertAndSend")
                        || target(scan, c)
                                .filter(t ->
                                        TransactionFacts.writePath(scan, t, 3).isPresent())
                                .isPresent())
                .toList();
        for (MethodCallExpr ack : calls) {
            if (!named(ack, "acknowledge", "basicAck", "nack", "basicNack", "basicReject")
                    || CodeContexts.isDeferred(ack)) {
                continue;
            }
            boolean kafka =
                    Annotations.has(m, "KafkaListener") && receiverType(ack).equals("Acknowledgment");
            boolean rabbit =
                    Annotations.has(m, "RabbitListener") && receiverType(ack).equals("Channel");
            boolean accepted = kafka && named(ack, "acknowledge") || rabbit && named(ack, "basicAck");
            boolean requeue = kafka && named(ack, "nack")
                    || rabbit
                            && named(ack, "basicNack", "basicReject")
                            && !ack.getArguments().isEmpty()
                            && ack.getArgument(ack.getArguments().size() - 1)
                                    .toString()
                                    .equals("true");
            for (MethodCallExpr write : writes) {
                if (ack.findAncestor(BlockStmt.class).orElse(null)
                        != write.findAncestor(BlockStmt.class).orElse(null)) {
                    continue;
                }
                if (accepted && before(ack, write)) {
                    issues.add(new Issue(
                            Kind.EARLY_MESSAGE_ACKNOWLEDGEMENT,
                            ack,
                            "Ошибка в " + write.getNameAsString() + " произойдёт уже после подтверждения сообщения"));
                    break;
                }
                if (requeue && !idempotent && before(write, ack)) {
                    issues.add(new Issue(
                            Kind.REDELIVERY_AFTER_WRITE,
                            ack,
                            "При повторной доставке может повториться " + write.getNameAsString()));
                    break;
                }
            }
        }
    }

    private void transactions(MethodDeclaration m, List<MethodCallExpr> calls) {
        String manager = TransactionFacts.manager(m);
        if (manager.isBlank() || !TransactionScopes.isTransactional(m)) {
            return;
        }
        AnnotationExpr tx = TransactionalAnnotations.transactionOf(m).orElseThrow();
        if (!member(tx, "noRollbackFor").isBlank()
                || !member(tx, "noRollbackForClassName").isBlank()
                || !member(tx, "dontRollbackOn").isBlank()) {
            return;
        }
        for (Statement s : m.getBody().orElseThrow().getStatements()) {
            if (!(s instanceof ThrowStmt fail) || !(fail.getExpression() instanceof ObjectCreationExpr exception)) {
                continue;
            }
            String name = exception.getType().getNameAsString();
            if (!UNCHECKED.contains(name) && !TransactionalAnnotations.coversChecked(tx, m, name)) {
                continue;
            }
            for (MethodCallExpr c : calls) {
                if (!before(c, fail)
                        || CodeContexts.isDeferred(c)
                        || c.findAncestor(TryStmt.class).isPresent()) {
                    continue;
                }
                MethodDeclaration inner = target(scan, c)
                        .filter(t -> TransactionScopes.throughProxy(c, t)
                                && TransactionScopes.isTransactional(t)
                                && !TransactionScopes.isAsync(t))
                        .orElse(null);
                if (inner == null) {
                    continue;
                }
                String other = TransactionFacts.manager(inner);
                if (other.isBlank() || other.equals(manager)) {
                    continue;
                }
                TransactionFacts.writePath(scan, inner, 4)
                        .ifPresent(path -> issues.add(new Issue(
                                Kind.INDEPENDENT_TRANSACTION_COMMIT,
                                c,
                                path + " использует " + other + ". Откат " + manager + " при " + name
                                        + " может не отменить эту запись")));
            }
            break;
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
