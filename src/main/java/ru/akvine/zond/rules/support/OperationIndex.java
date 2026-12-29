package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Общий для правил индекс точек вызова. Хранится в графе одного сканирования.
 * Распознавание разных видов операций ленивое, чтобы не разрешать все типы ради одного правила.
 */
public final class OperationIndex {
    private final CallGraph graph;
    private final Map<MethodDeclaration, List<Node>> sites = synchronizedIdentityMap();
    private final Map<Node, Optional<String>> network = synchronizedIdentityMap();
    private final Map<Node, Optional<String>> files = synchronizedIdentityMap();
    private final Map<MethodCallExpr, Boolean> database = synchronizedIdentityMap();
    private final Map<MethodCallExpr, Boolean> repositories = synchronizedIdentityMap();
    private final MethodEffects effects;

    public OperationIndex(CallGraph graph) {
        this.graph = graph;
        this.effects = new MethodEffects(graph, this);
    }

    public MethodEffects effects() {
        return effects;
    }

    public List<Node> sitesOf(MethodDeclaration method) {
        return lookup(sites, method, OperationIndex::collect);
    }

    public Optional<String> network(Node node) {
        return lookup(network, node, site -> simulated(site) ? Optional.empty() : HttpCalls.describe(site));
    }

    public Optional<String> file(Node node) {
        return lookup(files, node, site -> simulated(site) ? Optional.empty() : FileOperations.describe(site));
    }

    public boolean executesSql(MethodCallExpr call) {
        return lookup(database, call, this::databaseOperation);
    }

    public boolean repositoryAccess(MethodCallExpr call) {
        return lookup(repositories, call, site -> !simulated(site) && Repositories.isRepositoryCall(site)
                && effects.mayAccessDatabase(graph.targetsOf(site)));
    }

    public boolean simulated(Node node) {
        return node instanceof MethodCallExpr call && Nodes.enclosingCallable(call).orElse(null)
                instanceof MethodDeclaration method && graph.testMethod(method) && TestDoubles.simulated(call);
    }

    private boolean databaseOperation(MethodCallExpr call) {
        return DatabaseExecution.executes(call) && !simulated(call);
    }

    public boolean hasIoEffect(MethodCallExpr call) {
        return executesSql(call) || network(call).isPresent() || file(call).isPresent();
    }

    public static List<Node> collect(MethodDeclaration method) {
        if (method.getBody().isEmpty()) {
            return List.of();
        }
        List<Node> result = new ArrayList<>();
        method.getBody().get().walk(node -> {
            if ((node instanceof MethodCallExpr || node instanceof ObjectCreationExpr)
                    && Nodes.enclosingCallable(node).orElse(null) == method) {
                result.add(node);
            }
        });
        return List.copyOf(result);
    }

    // Не держим монитор во время разрешения типов, обхода графа или чтения другого индекса.
    private static <K, V> V lookup(Map<K, V> cache, K key, Function<K, V> create) {
        V existing = cache.get(key);
        if (existing != null) {
            return existing;
        }
        V computed = create.apply(key);
        V concurrent = cache.putIfAbsent(key, computed);
        return concurrent == null ? computed : concurrent;
    }

    private static <K, V> Map<K, V> synchronizedIdentityMap() {
        return Collections.synchronizedMap(new IdentityHashMap<>());
    }
}
