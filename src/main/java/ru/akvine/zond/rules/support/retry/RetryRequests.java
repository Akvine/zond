package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.retry.RetryKeys.Key;
import ru.akvine.zond.rules.support.web.ResponsePath;

import java.util.Set;

/** Выделяет повторяемую HTTP-запись по контракту клиента и конкретному аргументу запроса. */
public final class RetryRequests {
    private static final String HTTP = "org.springframework.http.";
    private static final String CLIENT = "org.springframework.web.client.";
    private static final Set<String> TEMPLATE = Set.of("RestTemplate", "RestOperations", "TestRestTemplate");
    private static final Set<String> EXECUTE = Set.of("retrieve", "exchange", "exchangeToMono", "exchangeToFlux");
    private static final Set<String> POST = Set.of("POST", "PostExchange", "PostMapping");
    private static final Set<String> HEADER = Set.of("RequestHeader", "Header", "HeaderParam");
    private final ResponsePath path;
    private final RetryKeys keys;

    public RetryRequests(ResponsePath path) {
        this.path = path;
        this.keys = new RetryKeys(path);
    }

    public Key sending(MethodCallExpr call, boolean reactiveRetry) {
        if (call.getScope().isEmpty()) {
            return null;
        }
        String method = call.getNameAsString();
        int count = call.getArguments().size();
        if (Evidence.named(call, "postForObject", "postForEntity", "postForLocation")) {
            return count >= 2 && template(call.getScope().get()) ? keys.entity(call.getArgument(1)) : null;
        }
        if (method.equals("exchange") && count >= 4 && template(call.getScope().get())) {
            return post(call.getArgument(1)) ? keys.entity(call.getArgument(2)) : null;
        }
        if (EXECUTE.contains(method) && fluentPost(call, path) && RetryCompletion.executed(call, path, reactiveRetry)) {
            return keys.fluent(call);
        }
        return null;
    }

    private static boolean template(Expression input) {
        String type = LocalTypes.typeOf(input).orElse("");
        if (!TEMPLATE.contains(type)) {
            return false;
        }
        String owner = type.equals("TestRestTemplate") ? "org.springframework.boot.test.web.client." : CLIENT;
        return LibraryTypes.compatible(input, type, owner + type);
    }

    private boolean post(Expression verb) {
        Expression method = path.initial(verb);
        return LibrarySymbols.constantOwner(method, HTTP + "HttpMethod") && LibrarySymbols.constantName(method).equals("POST");
    }

    public static boolean fluentPost(MethodCallExpr terminal, ResponsePath path) {
        Expression next = terminal;
        for (int step = 0; step < 32 && next instanceof MethodCallExpr call && call.getScope().isPresent(); step++) {
            Expression receiver = call.getScope().get();
            if (call.getNameAsString().equals("post") && call.getArguments().isEmpty()) {
                return fluentClient(receiver);
            }
            if (call.getNameAsString().equals("method") && call.getArguments().size() == 1) {
                Expression verb = path.initial(call.getArgument(0));
                return LibrarySymbols.constantOwner(verb, HTTP + "HttpMethod")
                        && LibrarySymbols.constantName(verb).equals("POST") && fluentClient(receiver);
            }
            next = path.initial(receiver);
        }
        return false;
    }

    public static boolean fluentClient(Expression receiver) {
        String name = LocalTypes.typeOf(receiver).orElse("");
        return switch (name) {
            case "RestClient" -> LibraryTypes.compatible(receiver, name, CLIENT + name);
            case "WebClient" -> LibraryTypes.compatible(receiver, name, "org.springframework.web.reactive.function.client.WebClient");
            default -> false;
        };
    }

    public Key declarative(MethodCallExpr call, MethodDeclaration target) {
        if (!Annotations.hasAny(target, POST) || idempotent(target)) {
            return null;
        }
        if (Annotations.has(target, "PostMapping")
                && target.findAncestor(TypeDeclaration.class).filter(owner -> Annotations.has(owner, "FeignClient")).isEmpty()) {
            return null;
        }
        for (int i = 0; i < Math.min(call.getArguments().size(), target.getParameters().size()); i++) {
            Parameter parameter = target.getParameter(i);
            AnnotationExpr header = Annotations.findEffective(parameter, HEADER).orElse(null);
            if (header != null && AnnotationValues.expressions(header, Set.of("value", "name")).stream()
                    .flatMap(value -> ConstantValues.evaluate(value).stream()).filter(String.class::isInstance)
                    .map(String.class::cast).anyMatch(RetryKeys::keyHeader)) {
                return keys.value(call.getArgument(i));
            }
        }
        return Key.MISSING;
    }

    public static boolean idempotent(MethodDeclaration method) {
        return Annotations.has(method, "Idempotent") || method.getParameters().stream()
                .anyMatch(parameter -> Annotations.has(parameter, "IdempotencyKey"))
                || method.getParentNode().filter(TypeDeclaration.class::isInstance)
                .map(TypeDeclaration.class::cast).filter(type -> Annotations.has(type, "Idempotent")).isPresent();
    }
}
