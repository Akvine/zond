package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.QueryOptions;
import ru.akvine.zond.rules.support.QuerySettingHistory;
import ru.akvine.zond.rules.support.RepositoryFetch;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Тот же Query можно выполнить несколько раз с разными графами, а сам граф можно дополнить до чтения. */
public final class RelationGraphs {
    private static final Set<String> GRAPH_HINTS = Set.of("javax.persistence.fetchgraph", "javax.persistence.loadgraph",
            "jakarta.persistence.fetchgraph", "jakarta.persistence.loadgraph");
    private static final int MAX_DEPTH = 8;
    private final ProjectClasses classes;
    private final Map<MethodDeclaration, Map<MethodCallExpr, Set<String>>> plans = new IdentityHashMap<>();

    public RelationGraphs(ProjectClasses classes) {
        this.classes = classes;
    }

    public boolean loaded(MethodCallExpr execution, String path) {
        return paths(execution).contains(path);
    }

    public Set<String> paths(MethodCallExpr execution) {
        if (execution == null) {
            return Set.of();
        }
        MethodDeclaration method = execution.findAncestor(MethodDeclaration.class).orElse(null);
        return method == null ? Set.of() : plans.computeIfAbsent(method, this::plans)
                .getOrDefault(execution, Set.of());
    }

    public Map<MethodCallExpr, Set<String>> plans(MethodDeclaration method) {
        QueryOptions options = new QueryOptions(method);
        Map<Node, QuerySettingHistory> histories = new IdentityHashMap<>();
        List<MethodCallExpr> attributes = new ArrayList<>();
        List<MethodCallExpr> executions = new ArrayList<>();
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (call.getScope().isEmpty() || Nodes.invocationOwner(call).orElse(null) != method) {
                continue;
            }
            if (hint(call)) {
                Node root = options.root(call.getScope().get());
                histories.computeIfAbsent(root, QuerySettingHistory::new).add(call, QuerySettingHistory.Action.SET);
            } else if (Evidence.named(call, "getResultList", "getResultStream", "list", "stream")) {
                executions.add(call);
            } else if (Evidence.named(call, "addAttributeNodes", "addSubgraph") && !ConstantValues.isUnreachable(call, null)) {
                attributes.add(call);
            }
        }
        if (histories.isEmpty()) {
            return Map.of();
        }
        for (MethodCallExpr execution : executions) {
            QuerySettingHistory history = histories.get(options.root(execution.getScope().orElseThrow()));
            if (history != null) {
                history.add(execution, QuerySettingHistory.Action.EXECUTE);
            }
        }
        Map<MethodCallExpr, Set<String>> result = new IdentityHashMap<>();
        for (QuerySettingHistory history : histories.values()) {
            for (QuerySettingHistory.Use use : history.uses()) {
                if (!use.carried()) {
                    result.put(use.execution(), fields(use, attributes, options));
                }
            }
        }
        return result;
    }

    public boolean hint(MethodCallExpr call) {
        if (!call.getNameAsString().equals("setHint") || call.getArguments().size() != 2) {
            return false;
        }
        Expression property = LocalTypes.initialExpression(call.getArgument(0));
        return AnnotationValues.text(property, classes).filter(GRAPH_HINTS::contains).isPresent()
                || property.isFieldAccessExpr() && Set.of("HINT_SPEC_FETCH_GRAPH", "HINT_SPEC_LOAD_GRAPH")
                .contains(property.asFieldAccessExpr().getNameAsString());
    }

    public Set<String> fields(QuerySettingHistory.Use use, List<MethodCallExpr> attributes, QueryOptions options) {
        Set<String> loaded = new HashSet<>();
        Expression start = options.value(use.setting().getArgument(1));
        if (!(start instanceof MethodCallExpr graph) || graph.getArguments().size() != 1
                || !Evidence.named(graph, "createEntityGraph", "getEntityGraph")) {
            return loaded;
        }
        Expression argument = LocalTypes.initialExpression(graph.getArgument(0));
        if (!argument.isClassExpr()) {
            String name = AnnotationValues.text(argument, classes).orElse(null);
            if (name != null && use.execution().getScope().isPresent()
                    && options.root(use.execution().getScope().get()) instanceof MethodCallExpr query
                    && query.getArguments().size() > 1 && query.getArgument(1).isClassExpr()) {
                ClassOrInterfaceDeclaration type = query.getArgument(1).asClassExpr().getType().toClassOrInterfaceType()
                        .flatMap(classes::resolve).orElse(null);
                if (type != null) {
                    RepositoryFetch.named(type, name, classes, loaded);
                }
            }
        }
        for (MethodCallExpr addition : attributes) {
            if (!Evidence.before(addition, use.execution()) || !QueryOptions.dominates(addition, use.execution())) {
                continue;
            }
            String prefix = path(addition.getScope().orElseThrow(), graph, options, MAX_DEPTH);
            if (prefix == null) {
                continue;
            }
            for (Expression attribute : addition.getArguments()) {
                AnnotationValues.text(LocalTypes.initialExpression(attribute), classes)
                        .ifPresent(value -> loaded.add(prefix + value));
            }
        }
        return loaded;
    }

    public String path(Expression receiver, MethodCallExpr graph, QueryOptions options, int budget) {
        if (budget <= 0) {
            return null;
        }
        Expression current = options.value(receiver);
        if (current == graph) {
            return "";
        }
        if (current instanceof MethodCallExpr sub && sub.getNameAsString().equals("addSubgraph")
                && !sub.getArguments().isEmpty() && sub.getScope().isPresent()) {
            String prefix = path(sub.getScope().get(), graph, options, budget - 1);
            String member = AnnotationValues.text(sub.getArgument(0), classes).orElse(null);
            if (prefix != null && member != null) {
                return prefix + member + ".";
            }
        }
        return null;
    }
}
