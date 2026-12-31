package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Подставляет обе координаты из одного вызова. Разные клиенты одного DAO не смешиваются. */
public final class PagePositions {
    private final ActiveInvocations entries;

    public PagePositions(List<SourceFile> sources) {
        entries = new ActiveInvocations(sources);
    }

    public record Issue(boolean offset, List<MethodCallExpr> route) {
    }

    public Issue inspect(PageRequestCall request) {
        return entries.first(request.site(), route -> inspect(request, route));
    }

    public Issue inspect(PageRequestCall request, List<CallGraph.Invocation> route) {
        Map<Node, Expression> arguments = new IdentityHashMap<>();
        for (CallGraph.Invocation invocation : route) {
            for (int i = 0; i < invocation.target().getParameters().size(); i++) {
                arguments.put(invocation.target().getParameter(i), invocation.site().getArgument(i));
            }
        }
        PageRole first = PageRole.resolve(request.number(), arguments, 0);
        PageRole second = PageRole.resolve(request.size(), arguments, 0);
        if (first != PageRole.OFFSET && !(first == PageRole.SIZE && second == PageRole.NUMBER)) {
            return null;
        }
        InvocationNumbers numbers = entries.arguments(request.site(), route);
        if (numbers == null || first == PageRole.OFFSET && Integer.valueOf(1).equals(numbers.integer(request.size()))) {
            return null;
        }
        return new Issue(first == PageRole.OFFSET, route.stream().map(CallGraph.Invocation::site).toList());
    }
}
