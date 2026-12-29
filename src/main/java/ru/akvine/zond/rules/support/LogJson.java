package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.privacy.JsonReaders;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** JSON-строка экранирует CR и LF, а чтение значения из узла восстанавливает исходный текст. */
public final class LogJson {
    private static final Set<String> TEXT_READS = Set.of("asString", "asText", "textValue", "stringValue", "getAsString");
    private static final Set<String> LOOKUPS = Set.of("get", "path", "at", "getAsJsonObject", "getAsJsonArray");
    private static final int MAX_LINKS = 12;

    private LogJson() {
    }

    public static Optional<List<Expression>> inputs(MethodCallExpr call) {
        Expression scope = call.getScope().orElse(null);
        if (scope == null) {
            return Optional.empty();
        }
        String name = call.getNameAsString();
        if (TEXT_READS.contains(name)) {
            return treeValue(scope).map(List::of);
        }
        if (call.getArguments().isEmpty()) {
            return Optional.empty();
        }
        if (encoder(call) || tree(call)) {
            return Optional.of(List.of());
        }
        if (name.equals("fromJson") && JsonReaders.gson(scope)
                || name.equals("readValue") && JsonReaders.jackson(scope)) {
            return Optional.of(List.of(decoded(call.getArgument(0))));
        }
        return Optional.empty();
    }

    public static boolean encoder(MethodCallExpr call) {
        String name = call.getNameAsString();
        return switch (name) {
            case "toJson" -> call.getScope().filter(JsonReaders::gson).isPresent();
            case "writeValueAsString", "writeValueAsBytes" -> call.getScope().filter(JsonReaders::jackson).isPresent();
            default -> false;
        };
    }

    public static boolean tree(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "toJsonTree" -> call.getScope().filter(JsonReaders::gson).isPresent();
            case "valueToTree", "readTree" -> call.getScope().filter(JsonReaders::jackson).isPresent();
            default -> false;
        };
    }

    public static Expression decoded(Expression json) {
        Expression source = new LocalDefinitions(json).source(json);
        if (source instanceof MethodCallExpr call && !call.getArguments().isEmpty()
                && (encoder(call) || tree(call))) {
            return call.getArgument(0);
        }
        return json;
    }

    public static Optional<Expression> treeValue(Expression input) {
        LocalDefinitions definitions = new LocalDefinitions(input);
        Expression current = definitions.source(input);
        Expression property = null;
        for (int step = 0; step < MAX_LINKS && current instanceof MethodCallExpr call; step++) {
            if (tree(call) && !call.getArguments().isEmpty()) {
                Expression value = call.getArgument(0);
                if (call.getNameAsString().equals("readTree")) {
                    value = decoded(value);
                }
                return Optional.of(property == null ? value : entry(value, property));
            }
            if (!LOOKUPS.contains(call.getNameAsString()) || call.getScope().isEmpty()) {
                break;
            }
            if (call.getNameAsString().equals("get") && call.getArguments().size() == 1) {
                property = call.getArgument(0);
            }
            current = definitions.source(call.getScope().get());
        }
        return Optional.empty();
    }

    public static Expression entry(Expression value, Expression property) {
        Expression source = LocalTypes.initialExpression(value);
        if (!(source instanceof MethodCallExpr map) || !map.getNameAsString().equals("of")
                || !LibrarySymbols.on(map, "java.util.Map")) {
            return value;
        }
        String key = LogBindings.text(property).orElse(null);
        if (key != null) {
            for (int i = 0; i + 1 < map.getArguments().size(); i += 2) {
                if (LogBindings.text(map.getArgument(i)).filter(key::equals).isPresent()) {
                    return map.getArgument(i + 1);
                }
            }
        }
        return value;
    }
}
