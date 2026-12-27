package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Sink;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Операции коллекции после разрешения аргументов драйвера или литералов сценария. */
public final class MongoOperations {
    private static final Set<String> FILTERS = Set.of("find", "findOne", "deleteOne", "deleteMany", "countDocuments",
            "findOneAndDelete", "updateOne", "updateMany", "findOneAndUpdate", "replaceOne", "findOneAndReplace");

    private MongoOperations() {
    }

    public static boolean supported(String name) {
        return FILTERS.contains(name) || name.equals("createIndex") || name.equals("aggregate");
    }

    public static void collection(String name, List<YamlNode> args, Sink sink) {
        YamlNode first = MongoFields.at(args, 0);
        if (FILTERS.contains(name)) {
            MongoFilter.check(first, sink);
        }
        YamlNode second = MongoFields.at(args, 1);
        YamlNode options = args.size() > 2 ? args.get(2) : YamlNode.map(1, Map.of());
        switch (name) {
            case "aggregate" -> MongoPipeline.check(first, false, YamlNode.missing(), sink);
            case "createIndex" -> MongoIndexes.check(first, second, sink);
            case "updateOne", "updateMany", "findOneAndUpdate" -> MongoMutation.update(first, second, options, sink);
            case "replaceOne", "findOneAndReplace" -> MongoMutation.replace(first, second, sink);
            default -> {
            }
        }
        if (name.startsWith("findOneAnd")) {
            YamlNode settings = name.equals("findOneAndDelete") ? second : options;
            MongoProjection.project(settings.get("projection"), false, sink);
            MongoProjection.sort(settings.get("sort"), false, sink);
        }
    }

    public static void cursor(String name, YamlNode value, boolean materialized, Sink sink) {
        switch (name) {
            case "projection" -> MongoProjection.project(value, false, sink);
            case "sort" -> MongoProjection.sort(value, false, sink);
            case "filter" -> MongoFilter.check(value, sink);
            case "limit", "skip" -> MongoProjection.window(name, value, false, materialized, sink);
            default -> {
            }
        }
    }
}
