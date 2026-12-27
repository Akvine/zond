package ru.akvine.zond.rules.support.retry;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.web.ResponsePath;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Ключ связывается с заголовками переданного запроса, а не с произвольным идентификатором в этом методе. */
public final class RetryKeys {
    public enum Key {
        MISSING, STABLE, CREATED_IN_ATTEMPT, UNKNOWN
    }

    private static final String HTTP = "org.springframework.http.";
    private static final Set<String> SETTERS = Set.of("set", "setAll", "add", "addAll", "put", "putAll", "header", "remove");
    private static final Set<String> KEY_HEADERS = Set.of("idempotency-key", "x-idempotency-key");
    private final ResponsePath path;
    private final Set<Node> copying = Collections.newSetFromMap(new IdentityHashMap<>());

    public RetryKeys(ResponsePath path) {
        this.path = path;
    }

    public Key entity(Expression argument) {
        Expression value = path.initial(argument);
        if (value instanceof ObjectCreationExpr entity
                && entity.getType().getNameAsString().equals("HttpEntity")
                && LibraryTypes.compatible(entity, "HttpEntity", HTTP + "HttpEntity")) {
            int size = entity.getArguments().size();
            if (size == 2) {
                return headers(entity.getArgument(1));
            }
            if (size == 1 && headersType(entity.getArgument(0))) {
                return headers(entity.getArgument(0));
            }
            return Key.MISSING;
        }
        if (value instanceof MethodCallExpr call && call.getNameAsString().equals("body")) {
            return fluent(call);
        }
        if (LocalTypes.typeOf(value).filter(type -> type.equals("HttpEntity") || type.equals("RequestEntity")).isPresent()) {
            return Key.UNKNOWN;
        }
        return Key.MISSING;
    }

    private static boolean headersType(Expression input) {
        return LocalTypes.typeOf(input).filter("HttpHeaders"::equals).isPresent()
                && LibraryTypes.compatible(input, "HttpHeaders", HTTP + "HttpHeaders");
    }

    private Key headers(Expression input) {
        Expression argument = path.value(input);
        Expression initial = path.initial(argument);
        if (initial.isNullLiteralExpr() || LibrarySymbols.constantOwner(initial, HTTP + "HttpHeaders")
                && LibrarySymbols.constantName(initial).equals("EMPTY")) {
            return Key.MISSING;
        }
        if (initial instanceof MethodCallExpr call && call.getNameAsString().equals("of")
                && LibrarySymbols.on(call, "java.util.Map")) {
            return pairs(call);
        }
        Key key = initial instanceof ObjectCreationExpr creation && creation.getArguments().isEmpty()
                && creation.getAnonymousClassBody().isEmpty() ? Key.MISSING : Key.UNKNOWN;
        return changedBefore(argument, key);
    }

    private Key changedBefore(Expression argument, Key initial) {
        Key key = initial;
        MethodDeclaration owner = argument.findAncestor(MethodDeclaration.class).orElse(null);
        Node declaration = LocalTypes.aliasRoot(argument).orElse(null);
        if (declaration == null || owner == null) {
            return key;
        }
        for (MethodCallExpr action : owner.findAll(MethodCallExpr.class)) {
            Expression receiver = action.getScope().orElse(null);
            if (receiver == null || !Evidence.before(action, argument) || Nodes.isInNestedScope(action, owner)
                    || LocalTypes.aliasRoot(receiver).orElse(null) != declaration || !path.reachable(action, owner)) {
                continue;
            }
            Key updated = update(action);
            if (updated != null) {
                key = updated;
            }
        }
        return key;
    }

    private Key pairs(MethodCallExpr map) {
        for (int i = 0; i + 1 < map.getArguments().size(); i += 2) {
            String name = literal(map.getArgument(i));
            if (name == null) {
                return Key.UNKNOWN;
            }
            if (keyHeader(name)) {
                return value(map.getArgument(i + 1));
            }
        }
        return Key.MISSING;
    }

    public Key fluent(MethodCallExpr terminal) {
        Expression current = terminal;
        for (int step = 0; step < 32 && current instanceof MethodCallExpr call; step++) {
            if (call.getNameAsString().equals("headers") && call.getArguments().size() == 1) {
                Expression argument = path.initial(call.getArgument(0));
                if (!argument.isLambdaExpr()) {
                    return headers(argument);
                }
                Key result = lambda(argument);
                if (result != null) {
                    return result;
                }
            }
            Key changed = update(call);
            if (changed != null) {
                return changed;
            }
            if (call.getScope().isEmpty()) {
                break;
            }
            Expression scope = path.value(call.getScope().get());
            if (scope.isNameExpr()) {
                Key previous = changedBefore(scope, null);
                if (previous != null) {
                    return previous;
                }
            }
            current = path.initial(scope);
        }
        return Key.MISSING;
    }

    private Key lambda(Expression expression) {
        if (expression.asLambdaExpr().getParameters().size() != 1) {
            return Key.UNKNOWN;
        }
        Node parameter = expression.asLambdaExpr().getParameter(0);
        Key result = null;
        for (MethodCallExpr action : expression.findAll(MethodCallExpr.class)) {
            if (action.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == parameter
                    && path.reachable(action, expression)) {
                Key updated = update(action);
                if (updated != null) {
                    result = updated;
                }
            }
        }
        return result;
    }

    private Key update(MethodCallExpr call) {
        String method = call.getNameAsString();
        if (method.equals("clear") && call.getArguments().isEmpty()) {
            return Key.MISSING;
        }
        if (!SETTERS.contains(method) || call.getArguments().isEmpty()) {
            return null;
        }
        Expression name = call.getArgument(0);
        if (method.equals("setAll") && path.initial(name) instanceof MethodCallExpr map
                && LibrarySymbols.on(map, "java.util.Map")) {
            Key result = pairs(map);
            return result == Key.MISSING ? null : result;
        }
        if ((method.equals("addAll") || method.equals("putAll")) && call.getArguments().size() == 1) {
            if (copying.size() >= 8 || !copying.add(call)) {
                return Key.UNKNOWN;
            }
            try {
                Key copied = headers(name);
                return copied == Key.MISSING ? null : copied;
            } finally {
                copying.remove(call);
            }
        }
        String text = literal(name);
        if (text == null) {
            return Key.UNKNOWN;
        }
        if (!keyHeader(text)) {
            return null;
        }
        if (method.equals("remove") || call.getArguments().size() < 2) {
            return Key.MISSING;
        }
        return value(call.getArgument(1));
    }

    private String literal(Expression expression) {
        return ConstantValues.evaluate(path.initial(expression)).filter(String.class::isInstance)
                .map(String.class::cast).orElse(null);
    }

    public static boolean keyHeader(String header) {
        return KEY_HEADERS.stream().anyMatch(header::equalsIgnoreCase);
    }

    public Key value(Expression expression) {
        Expression actual = path.initial(expression);
        if (actual.isNullLiteralExpr() || ConstantValues.evaluate(actual)
                .filter(String.class::isInstance).map(String.class::cast).filter(String::isBlank).isPresent()) {
            return Key.MISSING;
        }
        return fresh(actual, 0, Collections.newSetFromMap(new IdentityHashMap<>())) ? Key.CREATED_IN_ATTEMPT : Key.STABLE;
    }

    private boolean fresh(Expression expression, int depth, Set<Expression> seen) {
        if (depth >= 8 || seen.size() >= 64) {
            return false;
        }
        Expression actual = path.initial(expression);
        if (!seen.add(actual)) {
            return false;
        }
        if (actual instanceof MethodCallExpr call) {
            if (call.getNameAsString().equals("randomUUID") && LibrarySymbols.on(call, "java.util.UUID")
                    || Evidence.named(call, "nanoTime", "currentTimeMillis") && LibrarySymbols.on(call, "java.lang.System")
                    || call.getNameAsString().equals("random") && LibrarySymbols.on(call, "java.lang.Math")) {
                return true;
            }
            ResponsePath.Returned local = path.delegate(call);
            if (local != null) {
                return new RetryKeys(local.path()).fresh(local.expression(), depth + 1, seen);
            }
            if (call.getScope().isPresent() && fresh(call.getScope().get(), depth + 1, seen)) {
                return true;
            }
            for (Expression argument : call.getArguments()) {
                if (fresh(argument, depth + 1, seen)) {
                    return true;
                }
            }
        }
        if (actual.isBinaryExpr()) {
            return fresh(actual.asBinaryExpr().getLeft(), depth + 1, seen)
                    || fresh(actual.asBinaryExpr().getRight(), depth + 1, seen);
        }
        return false;
    }
}
