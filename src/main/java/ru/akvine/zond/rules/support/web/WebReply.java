package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.Set;

/** Отдельное состояние для каждой выходной ветви. Незнакомый построитель не считается ответом 200. */
public final class WebReply {
    private static final String ENTITY = "org.springframework.http.ResponseEntity";
    private static final Set<String> BUILDERS = Set.of(ENTITY,
            "org.springframework.web.reactive.function.server.ServerResponse",
            "org.springframework.web.servlet.function.ServerResponse");
    private static final Set<String> STEPS = Set.of("body", "bodyValue", "build", "header", "headers", "allow",
            "contentLength", "contentType", "location", "cacheControl", "eTag", "lastModified",
            "varyBy", "cookie", "cookies", "hint", "hints");
    private static final int LIMIT = 32;

    private final Expression site;
    private final ResponseHeaders headers = new ResponseHeaders();
    private Integer status;
    private boolean explicit;
    private ResponseContent content = ResponseContent.EMPTY;

    private WebReply(Expression site) {
        this.site = site;
    }

    public Expression site() {
        return site;
    }

    public Integer status() {
        return status;
    }

    public boolean explicit() {
        return explicit;
    }

    public ResponseHeaders headers() {
        return headers;
    }

    public ResponseContent content() {
        return content;
    }

    public static WebReply onPath(WebHandler handler, Expression input, ResponsePath path) {
        Expression value = path.initial(input);
        if (value instanceof MethodCallExpr call && wrapped(call)) {
            value = path.initial(call.getArgument(0));
        }
        WebReply result = new WebReply(input);
        if (result.parse(value, path, 0)) {
            result.explicit = true;
            return result;
        }
        if (!handler.rest() || value.isNullLiteralExpr() || unparsedResponse(handler, input)) {
            return null;
        }
        result.content = ResponseContent.from(path.value(input), path);
        result.status = result.content.problem() != null ? result.content.problem() : handler.declared();
        if (result.status == null && handler.annotation() == null) {
            if (LocalTypes.typeName(handler.method().getType()).equals("ProblemDetail")
                    || LibraryTypes.isType(value, "org.springframework.http.ProblemDetail")) {
                return null;
            }
            result.status = 200;
        }
        if (handler.method().getParameters().stream().anyMatch(parameter ->
                LocalTypes.typeName(parameter.getType()).equals("HttpServletResponse"))) {
            result.headers.unknown();
            if (handler.annotation() == null) {
                result.status = null;
            }
        }
        return result;
    }

    private static boolean unparsedResponse(WebHandler handler, Expression value) {
        String type = LocalTypes.typeName(handler.method().getType());
        if (type.equals("ResponseEntity") || type.equals("ServerResponse") || type.equals("HttpEntity")
                || type.equals("Mono") || type.equals("CompletionStage") || type.equals("CompletableFuture")) {
            return true;
        }
        return LibraryTypes.isType(value, ENTITY);
    }

    private static boolean wrapped(MethodCallExpr call) {
        return call.getArguments().size() == 1
                && (call.getNameAsString().equals("just") && LibrarySymbols.qualified(call, "reactor.core.publisher.Mono")
                || call.getNameAsString().equals("completedFuture")
                && LibrarySymbols.qualified(call, "java.util.concurrent.CompletableFuture"));
    }

    private boolean parse(Expression source, ResponsePath path, int depth) {
        if (depth >= LIMIT) {
            return false;
        }
        Expression expression = path.value(source);
        if (expression instanceof NameExpr name && LocalTypes.stableLocal(name).isPresent()) {
            Expression initial = LocalTypes.stableLocal(name).flatMap(VariableDeclarator::getInitializer).orElse(null);
            if (initial == null || !parse(initial, path, depth + 1)) {
                return false;
            }
            ResponseChanges changes = ResponseChanges.before(name, path);
            changes.calls().forEach(call -> headers.written(call, path));
            if (changes.uncertain()) {
                headers.unknown();
            }
            return true;
        }
        if (expression instanceof ObjectCreationExpr creation && LibraryTypes.isType(creation.getType(), ENTITY)) {
            return constructor(creation, path);
        }
        if (!(expression instanceof MethodCallExpr call)) {
            return false;
        }
        if (STEPS.contains(call.getNameAsString()) && call.getScope().isPresent()) {
            if (!parse(call.getScope().get(), path, depth + 1)) {
                return false;
            }
            if ((call.getNameAsString().equals("body") || call.getNameAsString().equals("bodyValue"))
                    && !call.getArguments().isEmpty()) {
                content = ResponseContent.from(call.getArgument(0), path);
            } else {
                headers.apply(call, path);
            }
            return true;
        }
        if (BUILDERS.stream().anyMatch(owner -> LibrarySymbols.qualified(call, owner))) {
            return factory(call, path);
        }
        ResponsePath.Returned resolved = path.delegate(call);
        return resolved != null && parse(resolved.path().initial(resolved.expression()), resolved.path(), depth + 1);
    }

    private boolean constructor(ObjectCreationExpr creation, ResponsePath path) {
        int arguments = creation.getArguments().size();
        if (arguments < 1 || arguments > 3) {
            return false;
        }
        status = ResponseCodes.of(path.initial(creation.getArgument(arguments - 1)));
        boolean headerConstructor = arguments == 2 && LibraryTypes.matches(creation.getArgument(0),
                Set.of("HttpHeaders", "MultiValueMap", "LinkedMultiValueMap"));
        if (arguments == 3 || headerConstructor) {
            headers.read(creation.getArgument(arguments - 2), path);
        }
        if (arguments >= 2 && !headerConstructor) {
            content = ResponseContent.from(creation.getArgument(0), path);
        }
        return true;
    }

    private boolean factory(MethodCallExpr call, ResponsePath path) {
        String method = call.getNameAsString();
        int arguments = call.getArguments().size();
        if (method.equals("status") && arguments == 1) {
            status = ResponseCodes.of(path.initial(call.getArgument(0)));
            return true;
        }
        if (method.equals("of") && arguments == 1) {
            content = ResponseContent.from(call.getArgument(0), path);
            status = content.problem();
            return true;
        }
        status = switch (method) {
            case "ok" -> 200;
            case "created" -> 201;
            case "accepted" -> 202;
            case "noContent" -> 204;
            case "badRequest" -> 400;
            case "notFound" -> 404;
            case "unprocessableEntity", "unprocessableContent" -> 422;
            case "internalServerError" -> 500;
            default -> null;
        };
        if (status == null) {
            return false;
        }
        if (method.equals("created") && arguments == 1) {
            headers.add(ResponseHeaders.LOCATION, null);
        }
        if (method.equals("ok") && arguments == 1) {
            content = ResponseContent.from(call.getArgument(0), path);
        }
        return true;
    }
}
