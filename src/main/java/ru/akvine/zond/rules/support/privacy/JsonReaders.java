package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.RenderFormat;

import java.util.Map;
import java.util.Set;

/** Целевой тип чтения JSON. Само создание ObjectReader ещё не записывает данные в модель. */
public final class JsonReaders {
    private static final Set<String> READS = Set.of("readValue", "readValues", "treeToValue", "convertValue",
            "fromJson", "updateValue");
    private static final Set<String> FACTORIES = Set.of("readerFor", "readerForListOf", "readerForArrayOf",
            "readerForMapOf", "readerForUpdating", "reader");

    public record Input(RenderShape shape, RenderFormat format) {}

    private JsonReaders() {
    }

    public static Input input(MethodCallExpr call) {
        String method = call.getNameAsString();
        if (!READS.contains(method) || call.getScope().isEmpty() || call.getArguments().isEmpty()
                || TestClasses.isInside(call)) {
            return null;
        }
        Expression scope = Nodes.unwrap(call.getScope().get());
        if (method.equals("fromJson")) {
            return call.getArguments().size() == 2 && gson(scope)
                    ? target(call.getArgument(1), RenderFormat.GSON) : null;
        }
        if (call.getArguments().size() == 1) {
            Expression reader = LocalTypes.initialExpression(scope);
            if (!(reader instanceof MethodCallExpr factory) || !FACTORIES.contains(factory.getNameAsString())
                    || !method.startsWith("read") || factory.getArguments().size() != 1
                    || !factory.getScope().map(JsonReaders::jackson).orElse(false)) {
                return null;
            }
            Expression argument = factory.getArgument(0);
            return factory.getNameAsString().equals("readerForUpdating")
                    ? new Input(RenderShapes.of(argument), RenderFormat.JACKSON) : target(argument, RenderFormat.JACKSON);
        }
        if (!jackson(scope)) {
            return null;
        }
        if (method.equals("updateValue")) {
            return new Input(RenderShapes.of(call.getArgument(0)), RenderFormat.JACKSON);
        }
        return target(call.getArgument(call.getArguments().size() - 1), RenderFormat.JACKSON);
    }

    public static Input target(Expression argument, RenderFormat format) {
        Expression token = LocalTypes.initialExpression(argument);
        if (format == RenderFormat.GSON && token instanceof MethodCallExpr method
                && method.getNameAsString().equals("getType") && method.getScope().isPresent()) {
            token = LocalTypes.initialExpression(method.getScope().get());
        }
        if (token.isClassExpr()) {
            return new Input(RenderShapes.of(token.asClassExpr().getType(), Map.of()), format);
        }
        Type type = token.isObjectCreationExpr() ? token.asObjectCreationExpr().getType()
                : LibraryTypes.declared(token).orElse(null);
        if (type == null) {
            return null;
        }
        boolean reference = format == RenderFormat.GSON
                ? LibraryTypes.compatible(type, "com.google.gson.reflect.TypeToken")
                : LibraryTypes.compatible(type, "com.fasterxml.jackson.core.type.TypeReference")
                || LibraryTypes.compatible(type, "tools.jackson.core.type.TypeReference");
        return reference ? LibraryTypes.argument(type, 0)
                .map(item -> new Input(RenderShapes.of(item, Map.of()), format)).orElse(null) : null;
    }

    public static boolean gson(Expression scope) {
        return name(scope).equals("Gson") && LibraryTypes.compatible(scope, "Gson", "com.google.gson.Gson");
    }

    public static boolean jackson(Expression scope) {
        String name = name(scope);
        String suffix = switch (name) {
            case "ObjectMapper", "ObjectReader", "ObjectWriter" -> "databind." + name;
            case "JsonMapper" -> "databind.json.JsonMapper";
            default -> "";
        };
        return !suffix.isEmpty() && (LibraryTypes.compatible(scope, name, "com.fasterxml.jackson." + suffix)
                || LibraryTypes.compatible(scope, name, "tools.jackson." + suffix));
    }

    public static String name(Expression scope) {
        return scope.isObjectCreationExpr() ? scope.asObjectCreationExpr().getType().getNameAsString()
                : LocalTypes.typeOf(scope).orElse("");
    }
}
