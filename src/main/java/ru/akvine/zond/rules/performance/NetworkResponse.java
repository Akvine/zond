package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.HttpCalls;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.concurrent.AwaitedValues;
import ru.akvine.zond.rules.support.concurrent.DelegatedWaits;
import ru.akvine.zond.rules.support.concurrent.WaitDependencies;

import java.util.Optional;
import java.util.Set;

/** Отправка запроса, создание ленивого объекта ответа и ожидание результата — разные события. */
public final class NetworkResponse {
    private static final Set<String> REACTIVE = Set.of("bodyToMono", "bodyToFlux", "exchangeToMono", "exchangeToFlux",
            "toEntityFlux", "toFuture");
    private static final Set<String> BLOCKING = Set.of("block", "blockFirst", "blockLast", "blockOptional");
    private static final Set<String> CLIENT_OPTIONS = Set.of("version", "connectTimeout", "followRedirects", "executor",
            "authenticator", "proxy", "cookieHandler", "sslContext", "sslParameters", "newWebSocketBuilder");
    private static final Set<String> SYNC_CLIENTS = Set.of("RestTemplate", "RestOperations", "RestClient");
    private static final Set<String> FUTURES = Set.of("Future", "CompletableFuture", "CompletionStage");
    private static final Set<String> PUBLISHERS = Set.of("Mono", "Flux");
    private static final Set<String> SYNC_METHODS = Set.of("getForObject", "getForEntity", "postForObject",
            "postForEntity", "postForLocation", "patchForObject", "send");
    private static final Set<String> REQUEST_BUILDERS = Set.of("get", "head", "post", "put", "patch", "delete",
            "options", "method", "uri", "retrieve", "body", "headers", "contentType", "accept", "cookie",
            "attribute", "attributes", "httpRequest", "version", "create", "builder", "mutate");
    private static final Set<String> REST_CLIENT_RESULT = Set.of("body", "toEntity", "toBodilessEntity", "exchange");

    private NetworkResponse() {
    }

    public static Optional<String> describe(Node node, CallGraph graph, Node entry) {
        Optional<String> operation = graph.operations().network(node);
        if (operation.isEmpty() || node instanceof MethodCallExpr call
                && (!ConnectionUse.mayConnect(call, entry) || !blocking(call, graph, entry))) {
            return Optional.empty();
        }
        return operation;
    }

    public static boolean blocking(MethodCallExpr request, CallGraph graph, Node caller) {
        MethodDeclaration contract = graph.declarationOf(request).orElse(null);
        Expression receiver = request.getScope().map(Nodes::unwrap).orElse(null);
        String client = clientType(receiver);
        String operation = request.getNameAsString();
        if (client.equals("HttpClient") && CLIENT_OPTIONS.contains(operation)) {
            return false;
        }
        boolean async = contract != null && returns(contract, FUTURES, "java.util.concurrent.");
        boolean reactive = client.equals("WebClient")
                || receiver != null && client.equals("HttpClient") && HttpCalls.reactorClient(receiver)
                || contract != null && returns(contract, PUBLISHERS, "reactor.core.publisher.");
        if (!async && !reactive
                && (SYNC_METHODS.contains(operation) || client.equals("RestTemplate") || client.equals("RestOperations"))) {
            return true;
        }
        // Имя переменной restClient не задаёт семантику постороннего метода, например getStatus().
        boolean builder = client.equals("OkHttpClient") && operation.equals("newCall")
                || client.equals("RestClient") && (REQUEST_BUILDERS.contains(operation)
                        || receiver instanceof MethodCallExpr || REST_CLIENT_RESULT.contains(operation));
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
            if (name.endsWith("Async") && contract == null || name.equals("enqueue") || name.equals("toFuture")) {
                async = true;
            }
            reactive |= REACTIVE.contains(name);
            if (!SYNC_CLIENTS.contains(client) && callback(step)) {
                return false;
            }
        }
        if (async || reactive || builder) {
            return localWait(result, result, graph)
                    || caller instanceof MethodCallExpr site && site != request && localWait(site, result, graph);
        }
        return true;
    }

    public static boolean returns(MethodDeclaration contract, Set<String> names, String namespace) {
        String type = LocalTypes.typeName(contract.getType());
        return names.contains(type) && LibraryTypes.compatible(contract.getType(), namespace + type);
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
        return BLOCKING.contains(call.getNameAsString()) || WaitDependencies.blocking(call);
    }

    public static boolean terminal(MethodCallExpr call) {
        return waits(call) || ResponsePublishers.verifies(call)
                || call.getNameAsString().equals("execute") && call.getArguments().isEmpty();
    }

    public static boolean localWait(Expression site, Expression result, CallGraph graph) {
        Node iteration = Loops.enclosingIteration(site).orElse(null);
        Node boundary = iteration != null ? iteration : Nodes.enclosingCallable(site).orElse(null);
        if (boundary == null) {
            return false;
        }
        return boundary.findFirst(MethodCallExpr.class, wait -> wait != site
                && (terminal(wait) || DelegatedWaits.accepts(wait, graph))
                && Loops.enclosingIteration(wait).orElse(null) == iteration && WaitDependencies.immediate(wait, boundary)
                && AwaitedValues.first(wait, graph, NetworkResponse::terminal,
                        (source, invocation) -> source == result && invocation == site, ResponsePublishers::sources)
                .isPresent()).isPresent();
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
