package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.performance.PageOffset;
import ru.akvine.zond.rules.performance.PageQuery;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.InvocationFrame;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.PageRequestCall;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.RepositoryPagination;
import ru.akvine.zond.rules.support.SpringDataTypes;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Идёт от чтения в репозитории к созданию Pageable. Учитывает именно результат, переданный в запрос. */
public final class PageSorting {
    private static final Set<String> TYPES = Set.of("Pageable", "PageRequest", "QPageRequest");
    private final Map<CompilationUnit, SourceFile> files = new IdentityHashMap<>();
    private final Map<Node, Finding> findings = new IdentityHashMap<>();
    private final Map<Parameter, Boolean> handlers = new IdentityHashMap<>();
    private final Set<String> names = new HashSet<>();
    private final List<SourceFile> sources;
    private final ActiveInvocations entries;
    private final CallGraph graph;

    public record Finding(SourceFile source, Node origin, MethodCallExpr query, List<MethodCallExpr> route) {
    }

    public PageSorting(List<SourceFile> sources) {
        this.sources = sources;
        this.graph = CallGraph.of(sources);
        this.entries = new ActiveInvocations(sources);
        names.add("findAll");
        for (SourceFile source : sources) {
            files.put(source.unit(), source);
            for (Parameter parameter : source.nodesOf(Parameter.class)) {
                if (parameter.getParentNode().orElse(null) instanceof MethodDeclaration method
                        && TYPES.contains(RepositoryPagination.special(parameter.getType()))) {
                    names.add(method.getNameAsString());
                    if (PageOffset.handler(parameter) && !TestClasses.isInside(parameter) && !PageDefaults.sorted(parameter)) {
                        handlers.put(parameter, false);
                    }
                }
            }
        }
    }

    public List<Finding> inspect() {
        for (SourceFile source : sources) {
            for (MethodCallExpr site : source.nodesOf(MethodCallExpr.class)) {
                if (site.getArguments().isEmpty()) {
                    continue;
                }
                if (names.contains(site.getNameAsString()) || inlinePage(site)) {
                    inspectQuery(site);
                }
                if (site.getParentNode().orElse(null) instanceof ReturnStmt && PageRequestCall.of(site) != null) {
                    inspectPublicResult(site);
                }
            }
        }
        handlers.forEach((parameter, used) -> {
            if (!used) {
                record(parameter, null, List.of());
            }
        });
        return new ArrayList<>(findings.values());
    }

    public static boolean inlinePage(MethodCallExpr site) {
        for (Expression argument : site.getArguments()) {
            if (argument instanceof MethodCallExpr call && PageRequestCall.of(call) != null) {
                return true;
            }
        }
        return false;
    }

    public void inspectQuery(MethodCallExpr site) {
        if (site.getScope().isEmpty()) {
            return;
        }
        Expression scope = site.getScope().get();
        if (!SpringDataTypes.receiver(scope) && !Repositories.isRepositoryCall(site)) {
            return;
        }
        MethodDeclaration method = graph.declarationOf(site).orElse(null);
        if (method != null && method.getBody().isPresent() || !ActiveInvocations.active(site)) {
            return;
        }
        for (int i = 0; i < site.getArguments().size(); i++) {
            Expression argument = site.getArgument(i);
            if (!PageQuery.pageable(argument, method, i, graph) && !(argument instanceof MethodCallExpr factory
                    && PageRequestCall.of(factory) != null)) {
                continue;
            }
            boolean sorted = SqlPageOrder.sorted(site, method);
            entries.first(site, route -> {
                InvocationFrame frame = InvocationFrame.resolve(graph, site, route);
                if (frame != null) {
                    check(site, sorted || SpecificationOrder.sorted(site, frame), frame.at(argument), route);
                }
                return null;
            });
        }
    }

    public void check(MethodCallExpr query, boolean sorted, InvocationFrame.Value argument, List<CallGraph.Invocation> route) {
        for (PageOrder.Selection page : new PageOrder().resolve(argument)) {
            if (page.origin() instanceof Parameter parameter && handlers.containsKey(parameter)) {
                handlers.put(parameter, true);
                if (!sorted && page.sort() != PageOrder.Sort.DEFINED && (page.number() == null || page.number() > 0)) {
                    record(parameter, query, route);
                }
            } else if (!sorted && page.unsorted()) {
                record(page.origin(), query, route);
            }
        }
    }

    public void inspectPublicResult(MethodCallExpr site) {
        if (!(Nodes.invocationOwner(site).orElse(null) instanceof MethodDeclaration method)
                || method.isPrivate() || !TYPES.contains(LocalTypes.typeName(method.getType()))
                || !graph.invocationsTo(sources, method, false).isEmpty() || !ActiveInvocations.active(site)) {
            return;
        }
        InvocationFrame frame = InvocationFrame.resolve(graph, site, List.of());
        if (frame != null) {
            check(null, false, frame.at(site), List.of());
        }
    }

    public void record(Node origin, MethodCallExpr query, List<CallGraph.Invocation> route) {
        SourceFile source = origin.findCompilationUnit().map(files::get).orElse(null);
        if (source != null && !findings.containsKey(origin)) {
            List<MethodCallExpr> calls = route.stream().map(CallGraph.Invocation::site).toList();
            findings.put(origin, new Finding(source, origin, query, calls));
        }
    }
}
