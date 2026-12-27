package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.rules.support.ConstantOperations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Заголовки одной ветви. Динамические имена и внешние обогащения запрещают вывод об отсутствии заголовка. */
public final class ResponseHeaders {
    public static final String LENGTH = "content-length";
    public static final String LOCATION = "location";
    public static final String ALLOW = "allow";
    public static final String CHALLENGE = "www-authenticate";
    public static final String RETRY_AFTER = "retry-after";
    private static final String HEADERS = "org.springframework.http.HttpHeaders";
    private static final Set<String> ADD = Set.of("header", "add", "set", "setHeader", "addHeader",
            "setIntHeader", "addIntHeader", "setDateHeader");
    private static final Set<String> FIXED = Set.of("setAllow", "setContentLength", "setLocation", "allow",
            "contentLength", "location");

    private final Map<String, String> values = new HashMap<>();
    private boolean uncertain;

    public boolean missing(String header) {
        return !uncertain && !values.containsKey(header);
    }

    public String value(String header) {
        return values.get(header);
    }

    public boolean includes(String header) {
        return values.containsKey(header);
    }

    public void add(String header, String value) {
        values.put(header.toLowerCase(Locale.ROOT), value);
    }

    public void unknown() {
        uncertain = true;
        values.clear();
    }

    public void read(Expression expression, ResponsePath path) {
        read(expression, path, 0);
    }

    private void read(Expression expression, ResponsePath path, int depth) {
        if (depth > 8) {
            unknown();
            return;
        }
        Expression current = path.value(expression);
        if (current.isNullLiteralExpr()) {
            return;
        }
        if (current instanceof NameExpr name && LocalTypes.stableLocal(name).isPresent()) {
            read(path.initial(name), path, depth + 1);
            ResponseChanges changes = ResponseChanges.before(name, path);
            changes.calls().forEach(call -> written(call, path, depth + 1));
            if (changes.uncertain()) {
                unknown();
            }
            return;
        }
        if (current instanceof ObjectCreationExpr headers && LibraryTypes.isType(headers.getType(), HEADERS)
                && headers.getArguments().isEmpty()) {
            headers.getAnonymousClassBody().ifPresent(declarations -> {
                for (BodyDeclaration<?> member : declarations) {
                    if (member instanceof InitializerDeclaration init) {
                        for (MethodCallExpr action : init.getBody().findAll(MethodCallExpr.class)) {
                            if (action.getScope().isEmpty() || action.getScope().get().isThisExpr()) {
                                apply(action, path, depth + 1);
                            }
                        }
                    }
                }
            });
            return;
        }
        if (LibrarySymbols.constantOwner(current, HEADERS) && LibrarySymbols.constantName(current).equals("EMPTY")) {
            return;
        }
        if (current instanceof MethodCallExpr call) {
            ResponsePath.Returned resolved = path.delegate(call);
            if (resolved != null) {
                read(resolved.expression(), resolved.path(), depth + 1);
                return;
            }
        }
        if (current instanceof LambdaExpr lambda && lambda.getParameters().size() == 1) {
            for (MethodCallExpr action : lambda.findAll(MethodCallExpr.class)) {
                if (action.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == lambda.getParameter(0)) {
                    if (action.getParentNode().orElse(null) == lambda.getBody()
                            || action.getParentNode().flatMap(parent -> parent.getParentNode()).orElse(null) == lambda.getBody()) {
                        apply(action, path, depth + 1);
                    } else {
                        unknown();
                        return;
                    }
                } else if (action.getArguments().stream().anyMatch(arg ->
                        LocalTypes.findDeclaration(arg).orElse(null) == lambda.getParameter(0))) {
                    unknown();
                    return;
                }
            }
            return;
        }
        unknown();
    }

    public void written(MethodCallExpr expression, ResponsePath path) {
        written(expression, path, 0);
    }

    private void written(MethodCallExpr expression, ResponsePath path, int depth) {
        List<MethodCallExpr> writes = new ArrayList<>();
        Expression part = expression;
        while (part instanceof MethodCallExpr call && writes.size() < 32) {
            writes.add(call);
            part = call.getScope().orElse(null);
        }
        for (MethodCallExpr call : writes.reversed()) {
            apply(call, path, depth);
        }
    }

    public void apply(MethodCallExpr call, ResponsePath path) {
        apply(call, path, 0);
    }

    private void apply(MethodCallExpr call, ResponsePath path, int depth) {
        String method = call.getNameAsString();
        if (method.equals("clear") || method.equals("reset")) {
            values.clear();
            uncertain = false;
        } else if (method.equals("headers") && call.getArguments().size() == 1) {
            read(call.getArgument(0), path, depth + 1);
        } else if (ADD.contains(method) && call.getArguments().size() >= 2) {
            String name = header(path.value(call.getArgument(0)));
            if (name == null) {
                unknown();
            } else {
                add(name, scalar(path.initial(call.getArgument(1))));
            }
        } else if (method.equals("remove") && call.getArguments().size() == 1) {
            String name = header(path.value(call.getArgument(0)));
            if (name == null) {
                unknown();
            } else {
                values.remove(name.toLowerCase(Locale.ROOT));
            }
        } else if (FIXED.contains(method) && !call.getArguments().isEmpty()) {
            String key = switch (method) {
                case "setLocation", "location" -> LOCATION;
                case "setAllow", "allow" -> ALLOW;
                default -> LENGTH;
            };
            add(key, scalar(path.initial(call.getArgument(0))));
        } else if (method.equals("putAll") || method.equals("put") || method.equals("addAll")
                || method.equals("setAll")) {
            unknown();
        }
    }

    public static String header(Expression name) {
        if (LibrarySymbols.constantOwner(name, HEADERS)) {
            return LibrarySymbols.constantName(name).replace('_', '-');
        }
        return scalar(name);
    }

    private static String scalar(Expression expression) {
        Long length = byteCount(expression, 0);
        if (length != null) {
            return length.toString();
        }
        return ConstantValues.evaluate(LocalTypes.initialExpression(expression)).map(Object::toString).orElse(null);
    }

    private static Long byteCount(Expression expression, int depth) {
        if (depth >= 8) {
            return null;
        }
        Expression value = LocalTypes.initialExpression(expression);
        if (value instanceof FieldAccessExpr field && field.getNameAsString().equals("length")) {
            return ResponseContent.byteLength(LocalTypes.initialExpression(field.getScope()));
        }
        if (value instanceof BinaryExpr change && (change.getOperator() == BinaryExpr.Operator.PLUS
                || change.getOperator() == BinaryExpr.Operator.MINUS)) {
            Long length = byteCount(change.getLeft(), depth + 1);
            Long adjustment = ConstantOperations.number(change.getRight());
            if (length != null && adjustment != null) {
                return change.getOperator() == BinaryExpr.Operator.PLUS ? length + adjustment : length - adjustment;
            }
        }
        return null;
    }
}
