package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.RepositoryPagination;

import java.util.List;
import java.util.Set;

/** Исключает контракты, которые во всех известных вызовах получают Pageable.unpaged() либо Limit.unlimited(). */
public final class PagedQueryUses {
    private static final Set<String> WINDOW = Set.of("Pageable", "PageRequest", "QPageRequest", "Limit");
    private static final Set<String> RESULT = Set.of("Page", "Slice", "Window");
    private final List<SourceFile> sources;
    private final CallGraph graph;
    private ActiveInvocations calls;

    public record Usage(boolean paged, MethodCallExpr call) {
    }

    public PagedQueryUses(List<SourceFile> sources) {
        this.sources = sources;
        this.graph = CallGraph.of(sources);
    }

    public static int position(MethodDeclaration method) {
        for (int index = 0; index < method.getParameters().size(); index++) {
            if (WINDOW.contains(RepositoryPagination.special(method.getParameter(index).getType()))) {
                return index;
            }
        }
        return -1;
    }

    public Usage inspect(MethodDeclaration method) {
        int position = position(method);
        if (position < 0) {
            return new Usage(RESULT.contains(LocalTypes.typeName(method.getType())), null);
        }
        List<CallGraph.Invocation> sites = graph.contractCallsTo(sources, method);
        if (sites.isEmpty()) {
            return new Usage(true, null);
        }
        if (calls == null) {
            calls = new ActiveInvocations(sources);
        }
        for (CallGraph.Invocation invocation : sites) {
            MethodCallExpr site = invocation.site();
            if (site.getArguments().size() <= position || !ActiveInvocations.active(site)) {
                continue;
            }
            Expression argument = site.getArgument(position);
            PageQuery query = new PageQuery(site, argument);
            Usage usage = calls.first(site, route -> query.paged(route, graph) ? new Usage(true, site) : null);
            if (usage != null) {
                return usage;
            }
        }
        return new Usage(false, null);
    }
}
