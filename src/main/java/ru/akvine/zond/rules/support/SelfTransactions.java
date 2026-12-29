package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Транзакция в точке прямого вызова, включая передачу управления закрытым помощникам без прокси. */
public final class SelfTransactions {
    private static final Set<String> LIFECYCLE = Set.of("PostConstruct", "PreDestroy");
    private final ClassOrInterfaceDeclaration owner;
    private final ParallelPipelines streams;
    private final Map<MethodDeclaration, SpringContexts.Context> contexts = new IdentityHashMap<>();
    private final Map<MethodDeclaration, Activity> entries = new IdentityHashMap<>();
    private boolean indexed;

    public SelfTransactions(ClassOrInterfaceDeclaration owner) {
        this(owner, ParallelPipelines.empty());
    }

    public SelfTransactions(ClassOrInterfaceDeclaration owner, ParallelPipelines streams) {
        this.owner = owner;
        this.streams = streams;
    }

    public enum Activity {
        UNREACHED, ACTIVE, INACTIVE, BOTH;

        public Activity merge(Activity other) {
            if (other == UNREACHED || other == this) {
                return this;
            }
            return this == UNREACHED ? other : BOTH;
        }
    }

    public record Call(Node site, MethodDeclaration target, boolean deferred) {
    }

    public Activity at(MethodDeclaration caller, Node site) {
        if (caller.isPrivate() && !indexed) {
            propagate();
        }
        Activity entry = caller.isPrivate() ? entries.getOrDefault(caller, Activity.INACTIVE) : directEntry(caller);
        return at(caller, site, entry);
    }

    public Activity directEntry(MethodDeclaration method) {
        return !Annotations.hasAny(method, LIFECYCLE) && context(method).entry().established()
                ? Activity.ACTIVE : Activity.INACTIVE;
    }

    public SpringContexts.Context context(MethodDeclaration method) {
        return contexts.computeIfAbsent(method, key -> SpringContexts.inspect(key, OperationIndex.collect(key)));
    }

    public Activity at(MethodDeclaration method, Node site, Activity entry) {
        SpringContexts.Context context = context(method);
        if (entry == Activity.BOTH) {
            return at(method, site, Activity.ACTIVE).merge(at(method, site, Activity.INACTIVE));
        }
        SpringContexts.Scope scope = context.at(site, entry == Activity.ACTIVE
                ? SpringContexts.Scope.DECLARATIVE : SpringContexts.Scope.NONE);
        if (scope == SpringContexts.Scope.POSSIBLE_CALLBACK || scope == SpringContexts.Scope.POSSIBLE_MANUAL) {
            return Activity.BOTH;
        }
        if (!scope.established()) {
            return Activity.INACTIVE;
        }
        ParallelPipelines.Callback parallel = streams.enclosing(site).orElse(null);
        if (parallel == null) {
            return Activity.ACTIVE;
        }
        // Транзакция, начатая внутри самой лямбды, принадлежит её потоку.
        if (TransactionScopes.enclosingCallback(site).filter(template -> Nodes.isInside(template, parallel.action()))
                .isPresent() && context.templates().at(site, false)
                        .filter(mode -> mode == TransactionTemplates.Propagation.ACTIVE).isPresent()) {
            return Activity.ACTIVE;
        }
        return Activity.BOTH;
    }

    public void propagate() {
        indexed = true;
        Map<MethodDeclaration, List<Call>> outgoing = new IdentityHashMap<>();
        Deque<MethodDeclaration> queue = new ArrayDeque<>();
        for (MethodDeclaration method : owner.getMethods()) {
            List<Node> sites = OperationIndex.collect(method);
            List<Call> calls = helpers(sites);
            for (SelfReferences.Invocation reference : SelfReferences.of(owner, method)) {
                if (reference.target().isPrivate()) {
                    calls.add(new Call(reference.site(), reference.target(), reference.deferred()));
                }
            }
            if (calls.isEmpty()) {
                continue;
            }
            contexts.computeIfAbsent(method, key -> SpringContexts.inspect(key, sites));
            outgoing.put(method, calls);
            if (!method.isPrivate() || Annotations.hasAny(method, LIFECYCLE)) {
                entries.put(method, directEntry(method));
                queue.addLast(method);
            }
        }
        // У каждого метода всего два возможных состояния входа. Рекурсия не размножает пути.
        while (!queue.isEmpty()) {
            MethodDeclaration caller = queue.removeFirst();
            for (Call call : outgoing.getOrDefault(caller, List.of())) {
                if (streams.skipped(call.site())) {
                    continue;
                }
                Activity current = entries.getOrDefault(call.target(), Activity.UNREACHED);
                Activity next = current.merge(call.deferred() ? Activity.INACTIVE
                        : at(caller, call.site(), entries.get(caller)));
                if (current != next) {
                    entries.put(call.target(), next);
                    queue.addLast(call.target());
                }
            }
        }
    }

    public List<Call> helpers(List<Node> sites) {
        List<Call> calls = new ArrayList<>();
        for (Node node : sites) {
            if (!(node instanceof MethodCallExpr call)) {
                continue;
            }
            List<MethodDeclaration> candidates = DeclaredMembers.of(owner).methods(call.getNameAsString());
            if (candidates.stream().noneMatch(MethodDeclaration::isPrivate) || !TransactionScopes.selfCall(call)) {
                continue;
            }
            MethodCalls.findCallee(call, candidates).filter(MethodDeclaration::isPrivate)
                    .ifPresent(method -> calls.add(new Call(call, method, false)));
        }
        return calls;
    }
}
