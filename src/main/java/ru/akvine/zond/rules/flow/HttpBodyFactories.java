package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;

/** Содержимое HttpEntity задаёт конструктор либо завершённая цепочка построителя ResponseEntity. */
public final class HttpBodyFactories {
    public static final String PROPERTY = "<spring.http.body>";
    private static final String RESPONSE = "org.springframework.http.ResponseEntity";
    private static final String ENTITY = "org.springframework.http.HttpEntity";
    private static final Set<String> FACTORIES = Set.of("ok", "accepted", "created", "status", "badRequest",
            "internalServerError", "unprocessableEntity", "unprocessableContent", "noContent", "notFound");
    private static final Set<String> MODIFIERS = Set.of("header", "headers", "allow", "eTag", "lastModified",
            "location", "cacheControl", "varyBy", "contentLength", "contentType");

    private HttpBodyFactories() {
    }

    public static boolean supported(Type type) {
        if (!type.isClassOrInterfaceType()) {
            return false;
        }
        String owner = switch (type.asClassOrInterfaceType().getNameAsString()) {
            case "ResponseEntity" -> RESPONSE;
            case "HttpEntity" -> ENTITY;
            case "RequestEntity" -> "org.springframework.http.RequestEntity";
            default -> null;
        };
        return owner != null && LibraryTypes.isType(type, owner);
    }

    public static FlowValue construct(ObjectCreationExpr creation, List<FlowValue> args) {
        String kind = creation.getType().getNameAsString();
        if (!(kind.equals("HttpEntity") || kind.equals("ResponseEntity"))
                || creation.getAnonymousClassBody().isPresent() || !supported(creation.getType())) {
            return null;
        }
        int count = args.size() - (kind.equals("ResponseEntity") ? 1 : 0);
        if (count < 0 || count > 2) {
            return null;
        }
        if (count == 0) {
            return FlowValue.nullValue("создан HTTP-ответ без тела", creation);
        }
        Expression first = Nodes.unwrap(creation.getArgument(0));
        if (count == 1) {
            String type = LocalTypes.typeOf(first).orElse("");
            if (type.equals("HttpHeaders") || type.equals("MultiValueMap")) {
                return FlowValue.nullValue("конструктору переданы только заголовки", creation);
            }
            if (type.isEmpty() && first.isMethodCallExpr()) {
                return FlowValue.maybeNull("тело HTTP-сообщения может отсутствовать", creation);
            }
        }
        return asBody(args.getFirst(), first);
    }

    public static FlowValue create(MethodCallExpr call, List<FlowValue> args) {
        String method = call.getNameAsString();
        if ((method.equals("ok") || method.equals("ofNullable")) && args.size() == 1
                && LibrarySymbols.qualified(call, RESPONSE)) {
            return asBody(args.getFirst(), call.getArgument(0));
        }
        if (method.equals("of") && args.size() == 1 && LibrarySymbols.qualified(call, RESPONSE)
                && Nodes.unwrap(call.getArgument(0)) instanceof MethodCallExpr input
                && LibrarySymbols.qualified(input, "java.util.Optional")) {
            if (input.getNameAsString().equals("empty")) {
                return FlowValue.nullValue("пустой Optional не содержит тела ответа", call);
            }
            if (input.getNameAsString().equals("of")) {
                return FlowValue.notNull("Optional содержит тело ответа", call);
            }
        }
        if (method.equals("body") && args.size() == 1 && builder(call)) {
            return asBody(args.getFirst(), call.getArgument(0));
        }
        if (method.equals("build") && args.isEmpty() && builder(call)) {
            return FlowValue.nullValue("HTTP-ответ построен без тела", call);
        }
        return null;
    }

    public static FlowValue asBody(FlowValue value, Expression source) {
        return value.isNull() || value.isNotNull() ? value
                : FlowValue.maybeNull("тело HTTP-сообщения может отсутствовать", source);
    }

    public static boolean builder(MethodCallExpr terminal) {
        Expression current = terminal.getScope().orElse(null);
        while (current instanceof MethodCallExpr step) {
            String method = step.getNameAsString();
            if (FACTORIES.contains(method)) {
                return LibrarySymbols.qualified(step, RESPONSE);
            }
            if (!MODIFIERS.contains(method)) {
                break;
            }
            current = step.getScope().orElse(null);
        }
        return false;
    }
}
