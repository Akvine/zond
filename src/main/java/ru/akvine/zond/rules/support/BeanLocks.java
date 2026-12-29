package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Общие блокировки при входе в закрытые методы. Для рекурсии и разных вызывающих берём пересечение. */
public final class BeanLocks {
    private final ClassOrInterfaceDeclaration owner;
    private final ParallelPipelines streams;
    private final boolean staticOnly;
    private final Map<MethodDeclaration, Set<String>> incoming = new IdentityHashMap<>();
    private boolean indexed;

    public BeanLocks(ClassOrInterfaceDeclaration owner, ParallelPipelines streams, boolean staticOnly) {
        this.owner = owner;
        this.streams = streams;
        this.staticOnly = staticOnly;
    }

    public record Access(MethodDeclaration method, boolean write, Set<String> held) {
    }

    public record Call(MethodDeclaration target, MethodCallExpr site) {
    }

    public Access access(MethodDeclaration method, Node site, boolean write) {
        if (method.isPrivate() && !indexed) {
            index();
        }
        return new Access(method, write, held(method, site));
    }

    public static Set<String> unsafeWriters(List<Access> sites) {
        Set<String> writers = new LinkedHashSet<>();
        Set<Set<String>> paths = new HashSet<>();
        for (Access site : sites) {
            paths.add(site.held());
        }
        for (Access site : sites) {
            if (site.write() && paths.stream().anyMatch(read -> !TaskLocks.excludeEachOther(site.held(), read))) {
                writers.add("'" + site.method().getNameAsString() + "'");
            }
        }
        return writers;
    }

    public Set<String> continuous(MethodDeclaration method, Node first, Node last) {
        ParallelPipelines.Callback parallel = streams.enclosing(first).orElse(null);
        if (parallel != null || CodeContexts.isDeferred(first)) {
            Node boundary = parallel == null ? first.findAncestor(LambdaExpr.class)
                    .map(Node.class::cast).orElse(first) : parallel.action();
            return Nodes.isInside(last, boundary)
                    ? new SharedLocks(boundary, staticOnly, false).continuous(first, last, Set.of()) : Set.of();
        }
        if (method.isPrivate() && !indexed) {
            index();
        }
        return new SharedLocks(method, staticOnly, false).continuous(first, last, incoming.getOrDefault(method, Set.of()));
    }

    public Set<String> held(MethodDeclaration method, Node site) {
        ParallelPipelines.Callback parallel = streams.enclosing(site).orElse(null);
        if (parallel != null || CodeContexts.isDeferred(site)) {
            Node boundary = parallel == null ? site.findAncestor(LambdaExpr.class)
                    .map(Node.class::cast).orElse(site) : parallel.action();
            return new SharedLocks(boundary, staticOnly, false).at(site);
        }
        Set<String> inherited = incoming.getOrDefault(method, Set.of());
        Set<String> acquired = new SharedLocks(method, staticOnly, false).at(site);
        if (inherited.isEmpty()) {
            return acquired;
        }
        if (acquired.isEmpty()) {
            return inherited;
        }
        Set<String> combined = new HashSet<>(acquired);
        combined.addAll(inherited);
        return Set.copyOf(combined);
    }

    public void index() {
        indexed = true;
        Map<MethodDeclaration, List<Call>> outgoing = new IdentityHashMap<>();
        Deque<MethodDeclaration> queue = new ArrayDeque<>();
        Set<MethodDeclaration> escaped = Collections.newSetFromMap(new IdentityHashMap<>());
        for (MethodDeclaration method : owner.getMethods()) {
            if (!method.isPrivate() || CodeContexts.isCalledByFramework(method)) {
                escaped.add(method);
            }
            for (MethodReferenceExpr reference : method.findAll(MethodReferenceExpr.class)) {
                DeclaredMembers.of(owner).methods(reference.getIdentifier()).stream()
                        .filter(MethodDeclaration::isPrivate).forEach(escaped::add);
            }
            for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
                List<MethodDeclaration> candidates = DeclaredMembers.of(owner).methods(call.getNameAsString());
                if (candidates.stream().noneMatch(MethodDeclaration::isPrivate)
                        || ConstantValues.isUnreachable(call, method) || streams.skipped(call)) {
                    continue;
                }
                MethodDeclaration callee = MethodCalls.findCallee(call, candidates).orElse(null);
                if (callee == null) {
                    candidates.stream().filter(MethodDeclaration::isPrivate)
                            .filter(target -> MethodCalls.matches(target, call)).forEach(escaped::add);
                } else if (callee.isPrivate()) {
                    if (TransactionScopes.selfCall(call) && Nodes.enclosingCallable(call).orElse(null) == method) {
                        outgoing.computeIfAbsent(method, ignored -> new ArrayList<>()).add(new Call(callee, call));
                    } else {
                        escaped.add(callee);
                    }
                }
            }
        }
        for (MethodDeclaration entry : escaped) {
            incoming.put(entry, Set.of());
            queue.addLast(entry);
        }
        while (!queue.isEmpty()) {
            MethodDeclaration caller = queue.removeFirst();
            for (Call call : outgoing.getOrDefault(caller, List.of())) {
                Set<String> previous = incoming.get(call.target());
                if (previous != null && previous.isEmpty()) {
                    continue;
                }
                Set<String> next = new HashSet<>(held(caller, call.site()));
                if (previous != null) {
                    next.retainAll(previous);
                }
                if (!next.equals(previous)) {
                    incoming.put(call.target(), Set.copyOf(next));
                    queue.addLast(call.target());
                }
            }
        }
    }
}
