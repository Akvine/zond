package ru.akvine.zond.rules.support.mongo;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.parsers.JsonDocument;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlNode.ScalarType;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.QueryTexts;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Вычисляет только доступные без запуска приложения части аргументов BSON. */
public final class MongoExpressions {
    private static final int MAX_DEPTH = 64;
    private static final int MAX_NODES = 4096;
    private static final Set<String> SETTINGS = Set.of("unique", "sparse", "partialFilterExpression", "arrayFilters",
            "upsert", "projection", "sort");
    private static final Set<String> UNRELATED = Set.of("returnDocument", "collation", "hint", "hintString", "let",
            "comment", "name", "background", "hidden", "version", "weights", "defaultLanguage", "languageOverride",
            "textVersion", "sphereVersion", "min", "max", "bypassDocumentValidation", "maxTime");
    private final MongoNames names;
    private final MethodCallExpr site;
    private int remaining = MAX_NODES;

    public MongoExpressions(MongoNames names, MethodCallExpr site) {
        this.names = names;
        this.site = site;
    }

    public YamlNode value(Expression expression) {
        return read(expression, 0);
    }

    private YamlNode read(Expression expression, int depth) {
        if (depth >= MAX_DEPTH || --remaining < 0) {
            return YamlNode.missing();
        }
        Expression current = Nodes.unwrap(expression);
        Expression initial = LocalTypes.initialExpression(current);
        if (current != initial) {
            YamlNode value = read(initial, depth + 1);
            if (value.isList() || value.isMap()) {
                return MongoWrites.apply(current, site, value, this, depth + 1);
            }
            return value;
        }
        if (current instanceof MethodCallExpr call) {
            return call(call, depth + 1);
        }
        if (current instanceof ObjectCreationExpr creation) {
            return create(creation, depth + 1);
        }
        if (current.isNullLiteralExpr()) {
            return YamlNode.scalar(1, "null", ScalarType.NULL);
        }
        String text = QueryTexts.constant(current).orElse(null);
        if (text != null) {
            return YamlNode.scalar(1, text);
        }
        Object value = ConstantValues.evaluate(current).orElse(null);
        if (value instanceof Number) {
            return YamlNode.scalar(1, value.toString(), ScalarType.NUMBER);
        }
        if (value instanceof Boolean) {
            return YamlNode.scalar(1, value.toString(), ScalarType.BOOLEAN);
        }
        return YamlNode.missing();
    }

    private List<YamlNode> arguments(List<Expression> arguments, int depth) {
        List<YamlNode> values = new ArrayList<>();
        for (Expression argument : arguments) {
            if (remaining <= 0) {
                return List.of(YamlNode.missing());
            }
            values.add(read(argument, depth));
        }
        return values;
    }

    private YamlNode create(ObjectCreationExpr creation, int depth) {
        String type = names.created(creation);
        if (type.isEmpty() || creation.getAnonymousClassBody().isPresent()) {
            return YamlNode.missing();
        }
        List<YamlNode> args = arguments(creation.getArguments(), depth);
        YamlNode first = MongoFields.at(args, 0);
        return switch (type) {
            case "Document", "BsonDocument" -> args.size() == 1 && first.isMap() ? first : pairs(args);
            case "BsonArray" -> args.isEmpty() ? YamlNode.list(1, List.of()) : first;
            case "BsonNull" -> YamlNode.scalar(1, "null", ScalarType.NULL);
            case "BsonString", "BsonInt32", "BsonInt64", "BsonDouble", "BsonBoolean" -> first;
            default -> args.isEmpty() ? YamlNode.map(1, Map.of()) : YamlNode.missing();
        };
    }

    private YamlNode call(MethodCallExpr call, int depth) {
        String name = call.getNameAsString();
        String owner = names.owner(call);
        if (owner.isEmpty()) {
            if (call.getScope().isEmpty() || !mutator(name) && !UNRELATED.contains(name)) {
                return YamlNode.missing();
            }
            return apply(call, read(call.getScope().get(), depth), depth);
        }
        List<YamlNode> args = arguments(call.getArguments(), depth);
        if ((owner.equals("Document") || owner.equals("BsonDocument")) && name.equals("parse")) {
            return JsonDocument.mongo(MongoFields.at(args, 0).text()).orElse(YamlNode.missing());
        }
        if (owner.equals("Map") && name.equals("of") || owner.equals("Collections") && name.equals("singletonMap")) {
            return pairs(args);
        }
        if ((owner.equals("List") || owner.equals("Set")) && name.equals("of")
                || owner.equals("Arrays") && name.equals("asList")
                || owner.equals("Collections") && (name.equals("singletonList") || name.equals("emptyList"))) {
            return YamlNode.list(1, args);
        }
        return MongoBuilders.build(owner, name, args);
    }

    private static YamlNode pairs(List<YamlNode> args) {
        if (args.size() % 2 != 0) {
            return YamlNode.missing();
        }
        Map<String, YamlNode> result = new LinkedHashMap<>();
        for (int i = 0; i < args.size(); i += 2) {
            String key = MongoFields.string(args.get(i));
            if (key == null) {
                return YamlNode.missing();
            }
            result.put(key, args.get(i + 1));
        }
        return YamlNode.map(1, result);
    }

    public static boolean mutator(String method) {
        return switch (method) {
            case "append", "put", "putAll", "clear", "remove", "expireAfter" -> true;
            default -> SETTINGS.contains(method);
        };
    }

    public YamlNode apply(MethodCallExpr call, YamlNode receiver, int depth) {
        if (!receiver.isMap() || depth >= MAX_DEPTH || remaining <= 0) {
            return YamlNode.missing();
        }
        String name = call.getNameAsString();
        if (UNRELATED.contains(name)) {
            return receiver;
        }
        List<YamlNode> args = arguments(call.getArguments(), depth);
        YamlNode first = MongoFields.at(args, 0);
        if (SETTINGS.contains(name)) {
            return MongoFields.merge(receiver, MongoFields.pair(name, first));
        }
        return switch (name) {
            case "expireAfter" -> MongoFields.merge(receiver,
                    MongoFields.pair("expireAfterSeconds", seconds(first, call)));
            case "append", "put" -> MongoFields.merge(receiver, pairs(args));
            case "putAll" -> MongoFields.merge(receiver, first);
            case "clear" -> YamlNode.map(1, Map.of());
            case "remove" -> remove(receiver, first);
            default -> YamlNode.missing();
        };
    }

    private static YamlNode remove(YamlNode receiver, YamlNode field) {
        String key = MongoFields.string(field);
        if (key == null) {
            return YamlNode.missing();
        }
        Map<String, YamlNode> result = new LinkedHashMap<>(receiver.entries());
        result.remove(key);
        return YamlNode.map(1, result);
    }

    private YamlNode seconds(YamlNode count, MethodCallExpr call) {
        Long amount = MongoFields.integer(count);
        if (amount == null || call.getArguments().size() != 2) {
            return YamlNode.missing();
        }
        Expression unit = LocalTypes.initialExpression(call.getArgument(1));
        if (unit instanceof FieldAccessExpr field
                && names.matches(Nodes.text(field.getScope()), "java.util.concurrent.TimeUnit")) {
            for (TimeUnit candidate : TimeUnit.values()) {
                if (field.getNameAsString().equals(candidate.name())) {
                    return MongoFields.number(candidate.toSeconds(amount));
                }
            }
        }
        return YamlNode.missing();
    }
}
