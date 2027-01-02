package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.TestPaths;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Индекс по запросу и значениям аргументов. Запросы к разным источникам между собой не сравниваются. */
public final class ReadPairs {
    private static final int MAX_ALTERNATIVES = 24;
    private final CallGraph graph;
    private final ReadSummaries summaries;
    private final ReadChanges changes;

    public record Site(MethodCallExpr call, ReadUse use) {
        public boolean indirect() {
            return call != use.origin();
        }

        public int line() {
            return call.getBegin().map(position -> position.line).orElse(0);
        }
    }

    public record Pair(SourceFile file, Site first, Site second, boolean exact, String guard) {
    }

    public ReadPairs(List<SourceFile> sources, ReadCache cache) {
        graph = CallGraph.of(sources);
        changes = new ReadChanges(graph);
        summaries = new ReadSummaries(graph, ProjectClasses.of(sources), changes, cache);
    }

    public void forEach(List<SourceFile> sources, boolean acrossMethods, Consumer<Pair> consumer) {
        for (SourceFile file : sources) {
            if (TestPaths.isTest(file.path())) {
                continue;
            }
            for (CallableDeclaration<?> method : file.nodesOf(CallableDeclaration.class)) {
                if (!TestClasses.isInside(method)) {
                    inspect(file, method, acrossMethods, consumer);
                }
            }
        }
    }

    public void inspect(SourceFile file, CallableDeclaration<?> method, boolean acrossMethods, Consumer<Pair> consumer) {
        List<MethodCallExpr> calls = new ArrayList<>();
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if ((ReadSource.candidate(call) || acrossMethods && graph.isLinked(call))
                    && Nodes.invocationOwner(call).orElse(null) == method) {
                calls.add(call);
            }
        }
        if (calls.size() < 2) {
            return;
        }
        calls.sort(Comparator.comparing(call -> call.getEnd().orElseThrow()));
        Map<ReadUse.Key, Deque<Site>> prior = new HashMap<>();
        Set<ReadUse.Key> reported = new HashSet<>();
        for (MethodCallExpr call : calls) {
            boolean reportedSite = false;
            for (ReadUse use : summaries.usesAt(call, null, acrossMethods ? ReadSummaries.CALL_DEPTH : 0)) {
                if (reported.contains(use.key())) {
                    continue;
                }
                Site second = new Site(call, use);
                Deque<Site> matches = prior.computeIfAbsent(use.key(), ignored -> new ArrayDeque<>());
                if (!reportedSite) {
                    for (Site first : matches) {
                        if (acrossMethods != (first.indirect() || second.indirect())) {
                            continue;
                        }
                        ReadConditions path = repeated(method, first, second);
                        if (!path.possible()) {
                            continue;
                        }
                        boolean exact = (!first.indirect() || graph.isExact(first.call()))
                                && (!second.indirect() || graph.isExact(second.call()));
                        consumer.accept(new Pair(file, first, second, exact, path.guard()));
                        reported.add(use.key());
                        reportedSite = true;
                        break;
                    }
                }
                if (matches.size() == MAX_ALTERNATIVES) {
                    matches.removeLast();
                }
                matches.addFirst(second);
            }
        }
    }

    public ReadConditions repeated(Node method, Site first, Site second) {
        ReadConditions path = first.use().conditions().and(second.use().conditions())
                .and(first.use().after()).and(second.use().before());
        boolean delegated = first.indirect() || second.indirect();
        if (!path.possible() || !(delegated ? ReadPaths.sameExecution(first.call(), second.call())
                : ReadPaths.runOneAfterAnother(first.call(), second.call()))
                || Nodes.isInside(first.call(), second.call()) || Nodes.isInside(second.call(), first.call())) {
            return ReadConditions.NEVER;
        }
        boolean managed = first.use().source().identityLookup() && second.use().source().identityLookup()
                && TransactionScopes.isInTransaction(first.call(), graph)
                && TransactionScopes.isInTransaction(second.call(), graph);
        return changes.unchanged(method, first.call(), second.call(), second.use().key(), managed, path);
    }
}
