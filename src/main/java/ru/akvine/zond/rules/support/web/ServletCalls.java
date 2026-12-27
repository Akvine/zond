package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Выбирает только объекты Servlet API и их потоки. Не полагается на имена переменных request и response. */
public final class ServletCalls {
    private static final Set<String> ACCESS = Set.of("getReader", "getInputStream", "getWriter", "getOutputStream",
            "getParameter", "getParameterMap", "getParameterNames", "getParameterValues", "isCommitted",
            "sendError", "sendRedirect", "reset", "resetBuffer", "flushBuffer", "setBufferSize", "setCharacterEncoding",
            "setHeader", "addHeader", "setDateHeader", "addDateHeader", "setIntHeader", "addIntHeader", "setStatus",
            "setContentLength", "setContentLengthLong", "setContentType", "setLocale", "addCookie", "setTrailerFields",
            "setRequest", "setResponse");
    private static final Set<String> OUTPUT = Set.of("flush", "close", "write", "print", "println", "append", "printf", "format");

    public record Event(MethodCallExpr call, Expression receiver, String operation, Node end) {
    }

    private ServletCalls() {
    }

    public static Map<Node, List<Event>> sequences(SourceFile source) {
        Map<Node, List<Event>> groups = new IdentityHashMap<>();
        boolean relevant = source.nodesOf(ClassOrInterfaceType.class).stream().anyMatch(type ->
                ServletReferences.knownType(type.getNameAsString()));
        if (!relevant) {
            return groups;
        }
        for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
            Event event = event(call);
            if (event == null || ConstantValues.isUnreachable(call, source.unit())) {
                continue;
            }
            Node owner = boundary(call);
            if (owner == null) {
                continue;
            }
            List<Event> events = groups.computeIfAbsent(owner, key -> new ArrayList<>());
            events.add(event);
        }
        for (TryStmt block : source.nodesOf(TryStmt.class)) {
            Node owner = boundary(block);
            if (owner == null || block.getResources().isEmpty()) {
                continue;
            }
            for (Expression resource : block.getResources()) {
                Expression initializer = resource.isVariableDeclarationExpr()
                        ? resource.asVariableDeclarationExpr().getVariable(0).getInitializer().orElse(null) : resource;
                if (initializer != null && LocalTypes.initialExpression(initializer) instanceof MethodCallExpr call
                        && isOutput(call) && call.getScope().isPresent()) {
                    groups.computeIfAbsent(owner, key -> new ArrayList<>())
                            .add(new Event(call, call, "close", block.getTryBlock()));
                }
            }
        }
        groups.values().forEach(events -> events.sort(Comparator.comparing(event -> event.end().getEnd().orElseThrow())));
        return groups;
    }

    private static Node boundary(Node call) {
        for (Node node = call; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof MethodDeclaration || node instanceof LambdaExpr || node instanceof SwitchEntry
                    || node instanceof CatchClause) {
                return node;
            }
        }
        return null;
    }

    private static Event event(MethodCallExpr call) {
        String operation = call.getNameAsString();
        Expression scope = call.getScope().orElse(null);
        Expression receiver;
        if (scope != null && ACCESS.contains(operation)) {
            receiver = scope;
        } else if (scope != null && OUTPUT.contains(operation)) {
            receiver = outputOwner(scope);
        } else if (operation.equals("forward") && call.getArguments().size() == 2 && dispatcher(scope)) {
            receiver = call.getArgument(1);
        } else {
            return null;
        }
        return receiver == null ? null : new Event(call, receiver, operation, call);
    }

    private static Expression outputOwner(Expression scope) {
        Expression current = scope;
        for (int step = 0; step < 8; step++) {
            Expression initial = LocalTypes.initialExpression(current);
            if (!(initial instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
                return null;
            }
            if (isOutput(call)) {
                return call;
            }
            if (!Set.of("printf", "format", "append").contains(call.getNameAsString())) {
                return null;
            }
            current = call.getScope().get();
        }
        return null;
    }

    private static boolean isOutput(MethodCallExpr call) {
        return call.getArguments().isEmpty() && (call.getNameAsString().equals("getWriter")
                || call.getNameAsString().equals("getOutputStream"));
    }

    private static boolean dispatcher(Expression scope) {
        if (scope == null) {
            return false;
        }
        if (scope instanceof MethodCallExpr factory && factory.getNameAsString().equals("getRequestDispatcher")) {
            return factory.getScope().flatMap(LocalTypes::typeOf)
                    .filter(name -> ServletReferences.requestType(name) || name.equals("ServletContext")).isPresent();
        }
        return LocalTypes.typeOf(scope).filter("RequestDispatcher"::equals).isPresent()
                && ServletReferences.servletType(scope, "RequestDispatcher");
    }
}
