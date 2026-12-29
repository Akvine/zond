package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Отправка запроса, создание ленивого объекта ответа и ожидание результата — разные события. */
public final class NetworkResponse {
    private static final Set<String> REACTIVE = Set.of("bodyToMono", "bodyToFlux", "exchangeToMono", "exchangeToFlux",
            "toEntityFlux", "toFuture");
    private static final Set<String> BLOCKING = Set.of("block", "blockFirst", "blockLast", "blockOptional");
    private static final Set<String> CLIENT_OPTIONS = Set.of("version", "connectTimeout", "followRedirects", "executor",
            "authenticator", "proxy", "cookieHandler", "sslContext", "sslParameters", "newWebSocketBuilder");
    private static final Set<String> SYNC_CLIENTS = Set.of("RestTemplate", "RestOperations", "RestClient");
    private static final Set<String> SYNC_METHODS = Set.of("getForObject", "getForEntity", "postForObject",
            "postForEntity", "postForLocation", "patchForObject", "send");
    private static final Set<String> REST_CLIENT_RESULT = Set.of("body", "toEntity", "toBodilessEntity", "exchange");

    private NetworkResponse() {
    }

    public static boolean blocking(MethodCallExpr request) {
        Expression receiver = request.getScope().map(Nodes::unwrap).orElse(null);
        String client = clientType(receiver);
        String operation = request.getNameAsString();
        if (client.equals("HttpClient") && CLIENT_OPTIONS.contains(operation)) {
            return false;
        }
        if (SYNC_METHODS.contains(operation) || client.equals("RestTemplate") || client.equals("RestOperations")) {
            return true;
        }
        boolean reactive = client.equals("WebClient");
        boolean async = false;
        boolean builder = client.equals("OkHttpClient") && operation.equals("newCall") || client.equals("RestClient");
        Expression result = request;
        for (MethodCallExpr step = request; step != null; step = next(step)) {
            result = step;
            String name = step.getNameAsString();
            if (BLOCKING.contains(name) || async && waits(step)) {
                return true;
            }
            if (builder && (name.equals("execute") || REST_CLIENT_RESULT.contains(name))) {
                return true;
            }
            if (name.endsWith("Async") || name.equals("enqueue") || name.equals("toFuture")) {
                async = true;
            }
            reactive |= REACTIVE.contains(name);
            if (!SYNC_CLIENTS.contains(client) && callback(step)) {
                return false;
            }
        }
        if (async || reactive || builder) {
            return localWait(result);
        }
        return true;
    }

    public static MethodCallExpr next(Expression value) {
        Node node = value;
        while (node.getParentNode().orElse(null) instanceof EnclosedExpr enclosing) {
            node = enclosing;
        }
        return node.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().orElse(null) == node ? call : null;
    }

    public static String clientType(Expression receiver) {
        if (receiver == null) {
            return "";
        }
        while (receiver instanceof MethodCallExpr call && call.getScope().isPresent()) {
            receiver = Nodes.unwrap(call.getScope().get());
        }
        String type = LocalTypes.findDeclaration(receiver).flatMap(LocalTypes::declaredType).orElse("");
        if (!type.isEmpty()) {
            return type;
        }
        if (receiver.isMethodCallExpr()) {
            return "";
        }
        String name = MethodCalls.receiverName(receiver);
        return switch (name) {
            case "webClient" -> "WebClient";
            case "restClient" -> "RestClient";
            case "httpClient" -> "HttpClient";
            case "okHttpClient" -> "OkHttpClient";
            case "restTemplate" -> "RestTemplate";
            default -> "";
        };
    }

    public static boolean waits(MethodCallExpr call) {
        String method = call.getNameAsString();
        int arguments = call.getArguments().size();
        return BLOCKING.contains(method) || method.equals("join") && arguments == 0
                || method.equals("get") && (arguments == 0 || arguments == 2);
    }

    public static boolean localWait(Expression result) {
        Node node = result;
        while (node.getParentNode().orElse(null) instanceof EnclosedExpr enclosing) {
            node = enclosing;
        }
        if (!(node.getParentNode().orElse(null) instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || ConstantValues.isReassigned(variable)) {
            return false;
        }
        BlockStmt block = variable.findAncestor(BlockStmt.class).orElse(null);
        if (block == null) {
            return false;
        }
        Node iteration = Loops.enclosingIteration(result).orElse(null);
        return block.findFirst(NameExpr.class, usage -> waitsOn(usage, variable, iteration)).isPresent();
    }

    public static boolean waitsOn(NameExpr usage, VariableDeclarator variable, Node iteration) {
        MethodCallExpr step = next(usage);
        while (step != null) {
            if (waits(step) || step.getNameAsString().equals("execute")) {
                return LocalTypes.aliasRoot(usage).orElse(null) == variable
                        && Loops.enclosingIteration(usage).orElse(null) == iteration;
            }
            step = next(step);
        }
        return false;
    }

    /** Проверяем тип и форму последнего аргумента, не печатая дерево с URL, сообщениями и комментариями. */
    public static boolean callback(MethodCallExpr call) {
        if (call.getArguments().isEmpty()) {
            return false;
        }
        Expression last = Nodes.unwrap(call.getArgument(call.getArguments().size() - 1));
        if (last instanceof CastExpr cast) {
            return callbackType(LocalTypes.typeName(cast.getType()));
        }
        if (last.isObjectCreationExpr()) {
            return callbackType(last.asObjectCreationExpr().getType().getNameAsString());
        }
        if (last.isMethodCallExpr()) {
            MethodCallExpr factory = last.asMethodCallExpr();
            return callbackType(factory.getNameAsString()) || factory.getScope().filter(Expression::isNameExpr)
                    .map(scope -> scope.asNameExpr().getNameAsString()).filter(NetworkResponse::callbackType).isPresent();
        }
        if (!last.isNameExpr() && !last.isFieldAccessExpr()) {
            return false;
        }
        return LocalTypes.findDeclaration(last).flatMap(LocalTypes::declaredType)
                .map(NetworkResponse::callbackType).orElseGet(() -> callbackType(MethodCalls.receiverName(last)));
    }

    public static boolean callbackType(String type) {
        return type.endsWith("Listener") || type.equals("listener") || type.endsWith("Callback") || type.equals("callback");
    }
}
