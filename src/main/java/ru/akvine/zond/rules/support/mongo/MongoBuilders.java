package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlNode.ScalarType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Формы BSON, создаваемые статическими фабриками Java-драйвера. */
public final class MongoBuilders {
    private MongoBuilders() {
    }

    public static YamlNode build(String owner, String name, List<YamlNode> args) {
        YamlNode first = MongoFields.at(args, 0);
        YamlNode second = MongoFields.at(args, 1);
        String field = MongoFields.string(first);
        return switch (owner) {
            case "Sorts", "Indexes", "Projections" -> fields(name, args);
            case "Filters" -> filter(name, args, first, second, field);
            case "Updates" -> update(name, args, field, second);
            case "Aggregates" -> stage(name, args, first);
            case "Accumulators" -> MongoFields.pair(field, MongoFields.pair("$" + name, second));
            default -> YamlNode.missing();
        };
    }

    private static YamlNode fields(String name, List<YamlNode> args) {
        return switch (name) {
            case "fields", "orderBy", "compoundIndex" -> combine(unpack(args), false);
            case "include", "ascending" -> named(args, MongoFields.number(1));
            case "exclude" -> named(args, MongoFields.number(0));
            case "excludeId" -> MongoFields.pair("_id", MongoFields.number(0));
            case "descending" -> named(args, MongoFields.number(-1));
            case "hashed", "text" -> named(args, YamlNode.scalar(1, name));
            case "geo2dsphere" -> named(args, YamlNode.scalar(1, "2dsphere"));
            case "geo2d" -> named(args, YamlNode.scalar(1, "2d"));
            case "computed" -> MongoFields.pair(MongoFields.string(MongoFields.at(args, 0)), MongoFields.at(args, 1));
            default -> YamlNode.missing();
        };
    }

    private static YamlNode named(List<YamlNode> args, YamlNode value) {
        Map<String, YamlNode> result = new LinkedHashMap<>();
        for (YamlNode argument : unpack(args)) {
            String name = MongoFields.string(argument);
            if (name == null) {
                return YamlNode.missing();
            }
            result.put(name, value);
        }
        return YamlNode.map(1, result);
    }

    private static YamlNode filter(String name, List<YamlNode> args, YamlNode first, YamlNode second, String field) {
        return switch (name) {
            case "eq" -> args.size() == 1 ? MongoFields.pair("_id", first) : MongoFields.pair(field, second);
            case "and", "or", "nor" -> MongoFields.pair("$" + name, YamlNode.list(1, unpack(args)));
            case "in", "nin", "all" -> MongoFields.pair(field, MongoFields.pair("$" + name,
                    YamlNode.list(1, unpack(args.subList(Math.min(1, args.size()), args.size())))));
            case "ne", "gt", "gte", "lt", "lte", "size", "exists", "elemMatch" ->
                    MongoFields.pair(field, MongoFields.pair("$" + name, second));
            case "empty" -> YamlNode.map(1, Map.of());
            default -> YamlNode.missing();
        };
    }

    private static YamlNode update(String name, List<YamlNode> args, String field, YamlNode value) {
        if (name.equals("combine")) {
            return combine(unpack(args), true);
        }
        String operator = switch (name) {
            case "currentTimestamp" -> "$currentDate";
            default -> "$" + name;
        };
        if (!MongoMutation.modifier(operator)) {
            return YamlNode.missing();
        }
        YamlNode argument = switch (name) {
            case "unset" -> YamlNode.scalar(1, "");
            case "currentDate" -> YamlNode.scalar(1, "true", ScalarType.BOOLEAN);
            case "currentTimestamp" -> MongoFields.pair("$type", YamlNode.scalar(1, "timestamp"));
            default -> value;
        };
        return MongoFields.pair(operator, MongoFields.pair(field, argument));
    }

    private static YamlNode stage(String name, List<YamlNode> args, YamlNode first) {
        return switch (name) {
            case "match", "project", "sort", "limit", "skip", "unwind", "count", "out", "merge",
                    "replaceWith", "replaceRoot", "sortByCount" -> MongoFields.pair("$" + name, first);
            case "group" -> {
                List<YamlNode> fields = new ArrayList<>();
                fields.add(MongoFields.pair("_id", first));
                if (args.size() > 1) {
                    fields.addAll(unpack(args.subList(1, args.size())));
                }
                yield MongoFields.pair("$group", combine(fields, false));
            }
            default -> YamlNode.missing();
        };
    }

    private static List<YamlNode> unpack(List<YamlNode> args) {
        return args.size() == 1 && args.get(0).isList() ? args.get(0).items() : args;
    }

    private static YamlNode combine(List<YamlNode> documents, boolean modifiers) {
        Map<String, YamlNode> result = new LinkedHashMap<>();
        for (YamlNode document : documents) {
            if (!document.isMap()) {
                return YamlNode.missing();
            }
            for (Map.Entry<String, YamlNode> entry : document.entries().entrySet()) {
                if (modifiers) {
                    result.merge(entry.getKey(), entry.getValue(), MongoFields::merge);
                } else {
                    result.put(entry.getKey(), entry.getValue());
                }
            }
        }
        return YamlNode.map(1, result);
    }
}
