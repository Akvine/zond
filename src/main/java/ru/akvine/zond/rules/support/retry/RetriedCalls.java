package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.retry.RetryKeys.Key;
import ru.akvine.zond.rules.support.web.ResponsePath;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Общий анализ синхронного пути повторов. В индексе остаются только места нарушений и их обоснование. */
public final class RetriedCalls {
    public enum Kind {
        UNPROTECTED, REGENERATED, NESTED
    }

    public record Finding(Node node, String detail) {
    }

    private static final PerSources<RetriedCalls> INDEX = new PerSources<>();
    private final Map<Kind, List<Finding>> findings = new EnumMap<>(Kind.class);
    private final Map<Kind, Set<Node>> reported = new EnumMap<>(Kind.class);

    private RetriedCalls(Review scan) {
        Walker walker = new Walker(scan, this);
        scan.methods().filter(method -> method.getBody().isPresent()).forEach(walker::start);
        reported.clear();
    }

    public static void inspect(Review scan, Kind kind) {
        RetriedCalls facts = INDEX.get(scan.context().sources(), sources -> new RetriedCalls(scan));
        for (Finding finding : facts.findings.getOrDefault(kind, List.of())) {
            scan.reportAt(finding.node(), finding.detail());
        }
    }

    private void add(Kind kind, Node node, String detail) {
        if (reported.computeIfAbsent(kind, key -> Collections.newSetFromMap(new IdentityHashMap<>())).add(node)) {
            findings.computeIfAbsent(kind, key -> new ArrayList<>()).add(new Finding(node, detail));
        }
    }

    public static final class Walker {
        private static final int MAX_METHODS = 72;
        private static final int MAX_DEPTH = 6;
        private final Review scan;
        private final RetriedCalls results;
        private final Map<MethodDeclaration, RetryPolicy> policies = new IdentityHashMap<>();
        private final Map<MethodDeclaration, List<MethodCallExpr>> actions = new IdentityHashMap<>();
        private int remaining;

        public Walker(Review scan, RetriedCalls results) {
            this.scan = scan;
            this.results = results;
        }

        public void start(MethodDeclaration method) {
            RetryPolicy policy = policies.computeIfAbsent(method, RetryPolicy::of);
            if (!policy.repeats()) {
                return;
            }
            boolean protectedOperation = RetryRequests.idempotent(method);
            ResponsePath.explore(method, method, path -> {
                remaining = MAX_METHODS;
                visit(method, policy, method, path, protectedOperation, RetryTrace.ROOT);
            });
        }

        private void visit(MethodDeclaration root, RetryPolicy policy, MethodDeclaration method,
                           ResponsePath path, boolean guarded, RetryTrace trace) {
            if (trace.callers().size() >= MAX_DEPTH || remaining-- <= 0) {
                return;
            }
            RetryRequests requests = new RetryRequests(path);
            for (MethodCallExpr call : actions.computeIfAbsent(method, this::calls)) {
                if (!path.reachable(call, method)) {
                    continue;
                }
                Key key = requests.sending(call, policy.family() == RetryPolicy.Family.SPRING_FRAMEWORK);
                if (key != null) {
                    if (!guarded && trace.reaches(call, policy, "RestClientException")) {
                        reportWrite(root, policy, call, key);
                    }
                    continue;
                }
                MethodDeclaration target = Evidence.target(scan, call).orElse(null);
                if (target == null || TransactionScopes.isAsync(target)) {
                    continue;
                }
                Key declared = requests.declarative(call, target);
                if (declared != null) {
                    if (!guarded && trace.reaches(call, policy, "")) {
                        reportWrite(root, policy, call, declared);
                    }
                    continue;
                }
                RetryPolicy nested = policies.computeIfAbsent(target, RetryPolicy::of);
                if (nested.repeats() && TransactionScopes.throughProxy(call, target)) {
                    if (trace.repeats(call, policy, target, nested)) {
                        reportNested(root, policy, target, nested, call);
                    }
                    continue;
                }
                if (target.getBody().isPresent() && remaining > 0) {
                    ResponsePath child = path.enter(call, target);
                    if (child != null) {
                        visit(root, policy, target, child, guarded || RetryRequests.idempotent(target), trace.enter(call));
                    }
                }
            }
        }

        private List<MethodCallExpr> calls(MethodDeclaration method) {
            return Evidence.inside(method)
                    .filter(call -> !Nodes.isInNestedScope(call, method) && !CodeContexts.isDeferred(call)
                            && !ConstantValues.isUnreachable(call, method))
                    .toList();
        }

        private void reportWrite(MethodDeclaration root, RetryPolicy policy, MethodCallExpr call, Key key) {
            String prefix = "Метод " + root.getNameAsString() + " допускает до " + policy.attempts() + " вызовов. ";
            if (key == Key.CREATED_IN_ATTEMPT) {
                results.add(Kind.REGENERATED, call, prefix + "Сформируйте ключ операции один раз до входа в политику повторов");
            } else if (key == Key.MISSING) {
                results.add(Kind.UNPROTECTED, call, prefix + "В этом POST не виден ключ идемпотентности. "
                        + "Проверьте, как получатель исключает повторное выполнение операции");
            }
        }

        private void reportNested(MethodDeclaration root, RetryPolicy outer, MethodDeclaration target,
                                  RetryPolicy inner, MethodCallExpr call) {
            BigInteger total = BigInteger.valueOf(outer.attempts()).multiply(BigInteger.valueOf(inner.attempts()));
            results.add(Kind.NESTED, call, root.getNameAsString() + " → " + target.getNameAsString()
                    + ". Если исчерпаны обе политики, число вызовов достигает "
                    + outer.attempts() + " × " + inner.attempts() + " = " + total);
        }
    }
}
