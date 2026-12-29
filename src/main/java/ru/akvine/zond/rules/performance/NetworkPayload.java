package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.BatchArgument;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;
import java.util.function.Predicate;

/** Только полезная нагрузка подтверждает отправку пачки. Заголовок, путь и параметры настройки её не подтверждают. */
public final class NetworkPayload {
    private static final Set<String> BODY = Set.of("RequestBody", "RequestPart", "Body");
    private static final Set<String> METADATA = Set.of("RequestHeader", "Header", "HeaderMap", "CookieValue",
            "Path", "PathParam", "PathVariable", "RequestAttribute", "SpringQueryMap");
    private static final Set<String> POST = Set.of("postForEntity", "postForObject", "postForLocation",
            "patchForObject", "put");

    private NetworkPayload() {
    }

    public static boolean carries(MethodCallExpr request, CallGraph graph, Predicate<Expression> source) {
        if (request.getArguments().isEmpty()) {
            return false;
        }
        MethodDeclaration contract = graph.declarationOf(request).orElse(null);
        if (contract != null && contract.getParameters().size() == request.getArguments().size()) {
            boolean explicit = contract.getParameters().stream().anyMatch(parameter -> Annotations.hasAny(parameter, BODY));
            for (int i = 0; i < contract.getParameters().size(); i++) {
                Parameter parameter = contract.getParameter(i);
                boolean payload = explicit ? Annotations.hasAny(parameter, BODY) : !Annotations.hasAny(parameter, METADATA);
                if (payload && matches(request.getArgument(i), source)) {
                    return true;
                }
            }
            return false;
        }
        String method = request.getNameAsString();
        if (POST.contains(method)) {
            return request.getArguments().size() > 1 && matches(request.getArgument(1), source);
        }
        if (method.equals("exchange") && request.getArguments().size() >= 3) {
            return matches(request.getArgument(2), source);
        }
        return request.getArguments().size() == 1 && matches(request.getArgument(0), source);
    }

    public static boolean matches(Expression argument, Predicate<Expression> source) {
        return BatchArgument.matches(argument, source, NetworkPayload::transfer);
    }

    /** Каждый преобразователь проверяется по классу. Произвольный toJson может выбрать только одну запись. */
    public static BatchArgument.Transfer transfer(Expression value) {
        if (value instanceof ObjectCreationExpr entity && !entity.getArguments().isEmpty()
                && entity.getAnonymousClassBody().isEmpty()
                && (LibraryTypes.isType(entity.getType(), "org.springframework.http.HttpEntity")
                || LibraryTypes.isType(entity.getType(), "org.springframework.http.RequestEntity"))) {
            // HttpEntity хранит ссылку на тело. Изменение списка до exchange меняет и фактическую отправку.
            return new BatchArgument.Transfer(Nodes.unwrap(entity.getArgument(0)), false);
        }
        if (!(value instanceof MethodCallExpr call) || call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return null;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        boolean known = switch (call.getNameAsString()) {
            case "writeValueAsString", "writeValueAsBytes" -> call.getArguments().size() == 1 && jackson(scope);
            case "toJson" -> LibraryTypes.isType(scope, "com.google.gson.Gson");
            case "objectToJson" -> LibraryTypes.isType(scope, "io.jmix.core.EntitySerialization");
            default -> false;
        };
        return known ? new BatchArgument.Transfer(Nodes.unwrap(call.getArgument(0)), true) : null;
    }

    public static boolean jackson(Expression scope) {
        return LibraryTypes.isType(scope, "com.fasterxml.jackson.databind.ObjectMapper")
                || LibraryTypes.isType(scope, "tools.jackson.databind.ObjectMapper")
                || LibraryTypes.isType(scope, "com.fasterxml.jackson.databind.ObjectWriter")
                || LibraryTypes.isType(scope, "tools.jackson.databind.ObjectWriter");
    }
}
