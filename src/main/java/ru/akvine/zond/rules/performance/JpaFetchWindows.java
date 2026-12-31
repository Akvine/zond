package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.DaoApi;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.QueryOptions;
import ru.akvine.zond.rules.support.QuerySettingHistory;
import ru.akvine.zond.rules.support.QueryVariants;
import ru.akvine.zond.rules.support.RepositoryFetch;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Ограничение количества строк, граф и текст должны принадлежать одному выполнению запроса. */
public final class JpaFetchWindows {
    private final ProjectClasses classes;
    private final JpaAssociations associations;
    private final RelationGraphs graphs;

    public record Finding(MethodCallExpr factory, MethodCallExpr limit, MethodCallExpr execution,
                          JpaAssociations.Fetch fetch, boolean conditional) {
    }

    public JpaFetchWindows(ProjectClasses classes, JpaAssociations associations) {
        this.classes = classes;
        this.associations = associations;
        this.graphs = new RelationGraphs(classes);
    }

    public List<Finding> inspect(SourceFile source) {
        JpaQueryWindows positions = new JpaQueryWindows(source);
        JpaQueryWindows limits = new JpaQueryWindows(source);
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            if (call.getArguments().size() == 1 && call.getScope().isPresent()) {
                if (call.getNameAsString().equals("setMaxResults")) {
                    limits.add(call);
                } else if (call.getNameAsString().equals("setFirstResult")) {
                    positions.add(call);
                }
            }
        }
        Map<MethodCallExpr, MethodCallExpr> pages = new IdentityHashMap<>();
        add(pages, positions.uses(source));
        add(pages, limits.uses(source));
        if (pages.isEmpty()) {
            return List.of();
        }
        QueryOptions options = new QueryOptions(source);
        List<Finding> findings = new ArrayList<>();
        for (MethodCallExpr execution : source.nodesOf(MethodCallExpr.class)) {
            MethodCallExpr limit = pages.get(execution);
            if (limit == null || !ActiveInvocations.active(execution)) {
                continue;
            }
            Node query = options.root(execution.getScope().orElseThrow());
            if (query instanceof MethodCallExpr factory && Evidence.named(factory, "createQuery", "createSelectionQuery")
                    && DaoApi.of(factory).orElse(null) == DaoApi.JPA) {
                Finding risk = inspect(factory, limit, execution, options);
                if (risk != null) {
                    findings.add(risk);
                }
            }
        }
        return findings;
    }

    public static void add(Map<MethodCallExpr, MethodCallExpr> pages, List<QuerySettingHistory.Use> uses) {
        for (QuerySettingHistory.Use use : uses) {
            if (!Evidence.named(use.execution(), "getResultList", "list", "getResultStream", "stream",
                    "getSingleResult", "getSingleResultOrNull", "uniqueResult", "uniqueResultOptional")) {
                continue;
            }
            Long value = ConstantOperations.number(use.setting().getArgument(0));
            boolean limit = use.setting().getNameAsString().equals("setMaxResults");
            if (value == null || value > 0 && (!limit || value < Integer.MAX_VALUE)) {
                pages.put(use.execution(), use.setting());
            } else if (limit && value == 0) {
                pages.remove(use.execution());
            }
        }
    }

    public Finding inspect(MethodCallExpr factory, MethodCallExpr limit, MethodCallExpr execution, QueryOptions options) {
        Expression input = factory.getArgument(0);
        Set<String> graph = graphs.paths(execution);
        CriteriaFetches.Selection criteria = new CriteriaFetches(classes, options).selection(input, factory);
        if (criteria != null) {
            Set<String> paths = new HashSet<>(criteria.paths());
            paths.addAll(graph);
            JpaAssociations.Fetch fetch = associations.collection(criteria.entity(), paths);
            return fetch == null ? null : new Finding(factory, limit, execution, fetch, false);
        }
        List<String> queries = QueryVariants.resolve(input);
        for (String jpql : queries) {
            RepositoryFetch.Plan plan = RepositoryFetch.plan(jpql).orElse(null);
            if (plan == null || plan.loaded().isEmpty() && graph.isEmpty()) {
                continue;
            }
            ClassOrInterfaceDeclaration entity = associations.entity(plan.entity(), null);
            Set<String> paths = new HashSet<>(plan.loaded());
            paths.addAll(graph);
            JpaAssociations.Fetch fetch = associations.collection(entity, paths);
            if (fetch != null) {
                return new Finding(factory, limit, execution, fetch, queries.size() > 1);
            }
        }
        return null;
    }
}
