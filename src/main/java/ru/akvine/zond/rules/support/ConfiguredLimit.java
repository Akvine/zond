package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.List;

/** Различает предел из конфигурации сервера и число, которое пришло вместе с данными. */
public final class ConfiguredLimit {
    private static final int MAX_DEPTH = 12;
    private int remaining = 48;

    public static boolean cap(Expression input, CallGraph graph) {
        if (PageBounds.cap(input)) {
            return true;
        }
        Expression source = LocalTypes.initialExpression(input);
        if (!source.isMethodCallExpr()) {
            return false;
        }
        Node scope = Nodes.enclosingCallable(input).orElse(null);
        if (scope == null) {
            return false;
        }
        InvocationNumbers numbers = new InvocationNumbers(graph, scope);
        InvocationFrame frame = new InvocationFrame(graph, numbers, null, null, null);
        return new ConfiguredLimit().bounded(frame.at(source), 0);
    }

    public boolean bounded(InvocationFrame.Value value, int depth) {
        if (--remaining < 0 || depth >= MAX_DEPTH) {
            return false;
        }
        Expression input = value.input();
        if (PageBounds.cap(input)) {
            return true;
        }
        if (input instanceof MethodCallExpr call) {
            if (source(call)) {
                return true;
            }
            if (call.getArguments().size() == 1 && Evidence.named(call, "parseInt", "parseLong", "valueOf")
                    && (LibrarySymbols.on(call, "java.lang.Integer") || LibrarySymbols.on(call, "java.lang.Long"))) {
                return bounded(value.nested(call.getArgument(0)), depth + 1);
            }
            if (JavaApiTypes.isMath(call) && call.getNameAsString().equals("min") && call.getArguments().size() == 2) {
                return bounded(value.nested(call.getArgument(0)), depth + 1)
                        || bounded(value.nested(call.getArgument(1)), depth + 1);
            }
        }
        List<InvocationFrame.Value> alternatives = value.sources();
        if (alternatives.isEmpty()) {
            return false;
        }
        for (InvocationFrame.Value choice : alternatives) {
            if (!bounded(choice, depth + 1)) {
                return false;
            }
        }
        return true;
    }

    public static boolean source(MethodCallExpr call) {
        if (call.getArguments().isEmpty() || !Evidence.named(call, "getProperty", "getRequiredProperty", "getenv")) {
            return false;
        }
        if (LibrarySymbols.on(call, "java.lang.System")) {
            return true;
        }
        Expression target = call.getScope().orElse(null);
        if (target == null) {
            return false;
        }
        String type = LocalTypes.typeOf(target).orElse("");
        return switch (type) {
            case "Properties" -> LibraryTypes.compatible(target, type, "java.util.Properties")
                    && !(LocalTypes.aliasRoot(target).orElse(null) instanceof Parameter);
            case "Environment", "ConfigurableEnvironment", "PropertyResolver" ->
                    LibraryTypes.compatible(target, type, "org.springframework.core.env." + type);
            default -> false;
        };
    }
}
