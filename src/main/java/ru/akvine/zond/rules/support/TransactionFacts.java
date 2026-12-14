package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import lombok.experimental.UtilityClass;

@UtilityClass
public class TransactionFacts {
    public boolean afterCommit(MethodDeclaration m) {
        return Annotations.find(m, "TransactionalEventListener")
                        .filter(a -> {
                            String phase = member(a, "phase");
                            return phase.isEmpty() || phase.endsWith("AFTER_COMMIT");
                        })
                        .isPresent()
                && !TransactionScopes.isAsync(m);
    }

    public String manager(MethodDeclaration m) {
        return TransactionalAnnotations.transactionOf(m)
                .map(a -> {
                    String name = member(a, "transactionManager");
                    return name.isEmpty() ? member(a, "value") : name;
                })
                .orElse("");
    }

    public boolean requiresNew(MethodDeclaration m) {
        return TransactionalAnnotations.transactionOf(m)
                .flatMap(TransactionalAnnotations::findOwnBehaviorPropagation)
                .filter("REQUIRES_NEW"::equals)
                .isPresent();
    }

    /** У Jakarta Transactional член value задаёт TxType, именем менеджера может быть только строка. */
    public String namedManager(MethodDeclaration method) {
        return TransactionalAnnotations.transactionOf(method)
                .stream()
                .flatMap(annotation -> AnnotationValues.expressions(annotation, Set.of("transactionManager", "value"))
                        .stream())
                .filter(Expression::isStringLiteralExpr)
                .map(expression -> expression.asStringLiteralExpr().asString())
                .filter(name -> !name.isBlank() && !name.contains("$"))
                .findFirst()
                .orElse("");
    }

    /** Имена одного @Bean обозначают один менеджер, даже если вызывающие методы выбрали разные имена. */
    public Map<String, String> managerAliases(Review scan) {
        Map<String, String> aliases = new HashMap<>();
        SpringConditions conditions = SpringConditions.of(scan.context());
        scan.methods().filter(method -> method.getType().isClassOrInterfaceType()
                && method.getType().asClassOrInterfaceType().getNameAsString().endsWith("TransactionManager"))
                .forEach(method -> {
                    if (!(method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                            || conditions.match(owner) != SpringConditions.Match.YES
                            || conditions.match(method) != SpringConditions.Match.YES) {
                        return;
                    }
                    AnnotationExpr bean = Annotations.find(method, "Bean")
                            .filter(a -> AnnotationOrigin.matches(a, "org.springframework.context.annotation"))
                            .orElse(null);
                    if (bean == null) {
                        return;
                    }
                    List<String> names = SpringConditions.values(bean, "name", "value");
                    if (names.size() < 2) {
                        return;
                    }
                    for (String name : names) {
                        aliases.merge(name, names.getFirst(), (left, right) -> left.equals(right) ? left : name);
                    }
                });
        return aliases;
    }

    public Optional<String> writePath(Review scan, MethodDeclaration start, int depth) {
        record Step(MethodDeclaration method, String path, int depth) {}
        Set<MethodDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Step> queue = new ArrayDeque<Step>();
        queue.add(new Step(start, start.getNameAsString(), 0));
        while (!queue.isEmpty()) {
            Step step = queue.removeFirst();
            if (!seen.add(step.method())) {
                continue;
            }
            for (MethodCallExpr c : inside(step.method()).toList()) {
                if (CodeContexts.isDeferred(c)
                        || TransactionScopes.enclosingCallback(c).isPresent()) {
                    continue;
                }
                String path = step.path() + " → " + c.getNameAsString();
                Optional<MethodDeclaration> next = target(scan, c);
                if (next.filter(t -> TransactionScopes.leavesTransaction(c, t)).isPresent()) {
                    continue;
                }
                if (writes(c) && !ReactiveFacts.reactiveWrite(scan, c)
                        || next.filter(t -> Annotations.has(t, "Modifying")).isPresent()) {
                    return Optional.of(path);
                }
                if (step.depth() < depth) {
                    next.ifPresent(t -> queue.add(new Step(t, path, step.depth() + 1)));
                }
            }
        }
        return Optional.empty();
    }

    // Только линейные ожидания. Длительности из альтернативных веток нельзя складывать.
    public long sleepTime(MethodDeclaration m) {
        long sum = 0;
        for (MethodCallExpr c : inside(m)
                .filter(c -> named(c, "sleep") && c.getArguments().size() == 1)
                .toList()) {
            if (c.findAncestor(IfStmt.class).isPresent()
                    || c.findAncestor(SwitchEntry.class).isPresent()
                    || c.findAncestor(LambdaExpr.class).isPresent()
                    || CodeContexts.isInCatch(c)) {
                continue;
            }
            String unit =
                    switch (receiver(c)) {
                        case "Thread", "TimeUnit.MILLISECONDS" -> "ms";
                        case "TimeUnit.SECONDS" -> "s";
                        case "TimeUnit.MINUTES" -> "m";
                        default -> "";
                    };
            if (unit.isEmpty()) {
                continue;
            }
            Expression argument = c.getArgument(0);
            long time = positive(literal(argument));
            if (argument instanceof MethodCallExpr duration
                    && named(duration, "ofSeconds", "ofMillis", "ofMinutes")
                    && receiver(duration).equals("Duration")
                    && duration.getArguments().size() == 1) {
                time = positive(literal(duration.getArgument(0)));
                unit = switch (duration.getNameAsString()) {
                    case "ofSeconds" -> "s";
                    case "ofMinutes" -> "m";
                    default -> "ms";};
            }
            if (time > 0) {
                time = millis(time + unit);
            }
            if (time > 0 && time < Long.MAX_VALUE - sum) {
                sum += time;
            }
        }
        return sum;
    }

    /** Паузы Spring Retry учитываем только при вызове через прокси и заданном фиксированном интервале. */
    public long retryWait(CallGraph.Call edge) {
        MethodDeclaration method = edge.target();
        long count = attempts(method);
        if (count < 2
                || !TransactionScopes.throughProxy(edge.site(), method)
                || TransactionScopes.isAsync(method)
                || CodeContexts.isDeferred(edge.site())) {
            return 0;
        }
        long delay = Annotations.find(method, "Retryable")
                .flatMap(a -> Queries.member(a, "backoff"))
                .filter(Expression::isAnnotationExpr)
                .map(Expression::asAnnotationExpr)
                .filter(a -> member(a, "multiplier").isEmpty()
                        && member(a, "delayExpression").isEmpty())
                .map(a -> positive(member(a, "delay").isEmpty() ? member(a, "value") : member(a, "delay")))
                .orElse(-1L);
        return delay > 0 && delay <= Long.MAX_VALUE / count ? delay * (count - 1) : 0;
    }

    public long attempts(MethodDeclaration method) {
        return Annotations.find(method, "Retryable")
                .map(a -> {
                    String value = member(a, "maxAttempts");
                    if (!value.isEmpty()) {
                        return positive(value);
                    }
                    String retries = member(a, "maxRetries");
                    if (!retries.isEmpty()) {
                        return positive(retries) + 1;
                    }
                    return -1L;
                })
                .orElse(-1L);
    }
}
