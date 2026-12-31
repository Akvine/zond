package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ActiveInvocations;
import ru.akvine.zond.rules.support.InvocationFrame;
import ru.akvine.zond.rules.support.PageLimits;
import ru.akvine.zond.rules.support.PageRequestCall;
import ru.akvine.zond.rules.support.QueryWindow;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.RepositoryPagination;
import ru.akvine.zond.rules.support.SpringDataTypes;
import ru.akvine.zond.rules.support.VisibleMethods;

import java.util.List;
import java.util.Set;

/** Контракт конкретного репозитория и перегрузки. У Slice, List и непостраничного вызова нет отдельного итога. */
public record PageQuery(MethodCallExpr site, Expression paging) {
    private static final Set<String> PAGING = Set.of("Pageable", "PageRequest", "QPageRequest");
    private static final String PAGE = "org.springframework.data.domain.Page";

    public static boolean returnsPage(MethodDeclaration method) {
        return method.getBody().isEmpty() && LocalTypes.typeName(method.getType()).equals("Page")
                && LibraryTypes.compatible(method.getType(), PAGE);
    }

    public static PageQuery of(MethodCallExpr site, CallGraph graph) {
        if (site.getScope().isEmpty() || site.getArguments().isEmpty()) {
            return null;
        }
        Expression scope = site.getScope().get();
        ClassOrInterfaceDeclaration owner = RepositoryEntities.repositoryOf(scope, graph.classes()).orElse(null);
        if (owner == null ? !SpringDataTypes.receiver(scope) : !SpringDataTypes.repository(owner)) {
            return null;
        }
        MethodDeclaration method = graph.declarationOf(site).orElse(null);
        if (method == null && owner != null) {
            List<MethodDeclaration> candidates = VisibleMethods.of(owner, site.getNameAsString()).stream()
                    .filter(candidate -> candidate.getParameters().size() == site.getArguments().size()).toList();
            if (candidates.size() > 1) {
                return null;
            }
            if (!candidates.isEmpty()) {
                method = candidates.getFirst();
            }
        }
        // findAll(Pageable) объявлен в библиотеке и может отсутствовать в исходниках.
        if (method == null ? !site.getNameAsString().equals("findAll") : !returnsPage(method)) {
            return null;
        }
        for (int i = 0; i < site.getArguments().size(); i++) {
            Expression argument = site.getArgument(i);
            if (pageable(argument, method, i, graph) && ActiveInvocations.active(site)) {
                return new PageQuery(site, argument);
            }
        }
        return null;
    }

    public static boolean pageable(Expression value, MethodDeclaration method, int index, CallGraph graph) {
        if (method != null) {
            return index < method.getParameters().size()
                    && PAGING.contains(RepositoryPagination.special(method.getParameter(index).getType()));
        }
        Expression source = LocalTypes.initialExpression(value);
        if (source instanceof MethodCallExpr call) {
            if (PageLimits.factory(call, 0) || graph.declarationOf(call)
                    .map(candidate -> RepositoryPagination.special(candidate.getType())).filter(PAGING::contains).isPresent()) {
                return true;
            }
            if (call.getScope().isPresent() && switch (call.getNameAsString()) {
                case "first", "withPage", "next", "previousOrFirst", "withSort" -> PageOffset.pageReceiver(call);
                default -> false;
            }) {
                return true;
            }
        }
        return LibraryTypes.declared(value).map(RepositoryPagination::special).filter(PAGING::contains).isPresent()
                || QueryWindow.argument(value, null, index) == QueryWindow.Argument.BOUNDED
                && LocalTypes.typeOf(value).map(PAGING::contains).orElse(false);
    }

    public boolean paged(List<CallGraph.Invocation> route, CallGraph graph) {
        InvocationFrame frame = InvocationFrame.resolve(graph, site, route);
        return frame != null && paged(frame.at(paging), 0);
    }

    public static boolean paged(InvocationFrame.Value value, int depth) {
        Expression input = value.input();
        if (depth >= 8 || input.isNullLiteralExpr()
                || QueryWindow.argument(input, null, 0) == QueryWindow.Argument.UNBOUNDED) {
            return false;
        }
        if (input instanceof MethodCallExpr call && PageRequestCall.of(call) != null) {
            return true;
        }
        List<InvocationFrame.Value> sources = value.sources();
        if (sources.isEmpty()) {
            return true;
        }
        for (InvocationFrame.Value source : sources) {
            if (paged(source, depth + 1)) {
                return true;
            }
        }
        return false;
    }
}
