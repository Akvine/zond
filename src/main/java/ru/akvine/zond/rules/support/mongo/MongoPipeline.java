package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Kind;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Sink;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;

/** Общая проверка стадий агрегации и более узкого набора стадий конвейера update. */
public final class MongoPipeline {
    private static final Set<String> STAGES = Set.of("$addFields", "$bucket", "$bucketAuto", "$changeStream",
            "$changeStreamSplitLargeEvent", "$collStats", "$count", "$currentOp", "$densify", "$documents", "$facet",
            "$fill", "$geoNear", "$graphLookup", "$group", "$indexStats", "$limit", "$listLocalSessions",
            "$listSampledQueries", "$listSearchIndexes", "$listSessions", "$lookup", "$match", "$merge", "$out",
            "$planCacheStats", "$project", "$querySettings", "$queryStats", "$redact", "$replaceRoot", "$replaceWith",
            "$sample", "$search", "$searchMeta", "$set", "$setWindowFields", "$shardedDataDistribution", "$skip",
            "$sort", "$sortByCount", "$unionWith", "$unset", "$unwind", "$vectorSearch", "$rankFusion", "$scoreFusion",
            "$score", "$listCatalog", "$operationMetrics");
    private static final Set<String> UPDATE = Set.of("$addFields", "$set", "$project", "$unset", "$replaceRoot",
            "$replaceWith");

    private static final Set<String> NO_WRITES = Set.of("$out", "$merge");
    private static final Set<String> FACET_EXCLUSIONS = Set.of("$collStats", "$facet", "$geoNear", "$indexStats",
            "$out", "$merge", "$planCacheStats", "$search", "$searchMeta", "$vectorSearch");

    private MongoPipeline() {
    }

    public static void check(YamlNode stages, boolean update, YamlNode filter, Sink sink) {
        check(stages, update, filter, Set.of(), ignored -> sink);
    }

    public static void check(YamlNode stages, boolean update, YamlNode filter, IntFunction<Sink> locations) {
        check(stages, update, filter, Set.of(), locations);
    }

    private static void check(YamlNode stages, boolean update, YamlNode filter, Set<String> excluded,
                              IntFunction<Sink> locations) {
        List<YamlNode> items = stages.items();
        for (int i = 0; i < items.size(); i++) {
            YamlNode stage = items.get(i);
            Sink sink = locations.apply(i);
            if (!stage.exists()) {
                continue;
            }
            if (!stage.isMap() || stage.entries().size() != 1) {
                sink.report(Kind.STAGE, "В каждом документе конвейера укажите ровно одну стадию.");
                continue;
            }
            Map.Entry<String, YamlNode> entry = stage.entries().entrySet().iterator().next();
            String name = entry.getKey();
            if (!STAGES.contains(name)) {
                if (!name.startsWith("$") || MongoOperators.confused(name, STAGES)
                        || MongoMutation.modifier(name)) {
                    sink.report(Kind.OPERATOR, "Проверьте имя оператора стадии конвейера MongoDB.");
                }
            } else if (excluded.contains(name)) {
                sink.report(Kind.NESTED_STAGE, name + " нельзя применять в данном вложенном конвейере MongoDB.");
            } else if (update && !UPDATE.contains(name)) {
                sink.report(Kind.UPDATE_STAGE, name + " нельзя применять в конвейере обновления MongoDB.");
            } else if (i + 1 < items.size() && (name.equals("$out") || name.equals("$merge"))) {
                sink.report(Kind.TERMINAL, name + " должен завершать конвейер.");
            } else if (MongoStageBody.valid(name, entry.getValue(), sink)) {
                stage(name, entry.getValue(), update, filter, sink);
            }
        }
    }

    private static void stage(String name, YamlNode value, boolean update, YamlNode filter, Sink sink) {
        switch (name) {
            case "$project" -> MongoProjection.project(value, true, sink);
            case "$sort" -> MongoProjection.sort(value, true, sink);
            case "$match" -> MongoFilter.check(value, sink);
            case "$skip", "$limit" -> MongoProjection.window(name, value, true, false, sink);
            case "$group" -> group(value, sink);
            case "$count" -> {
                String output = MongoFields.string(value);
                if (output != null && (output.isEmpty() || output.startsWith("$") || output.contains("."))) {
                    sink.report(Kind.COUNT, "Имя результата $count должно быть непустым, без точек и начального $.");
                }
            }
            case "$unwind" -> {
                String path = MongoFields.string(value.isMap() ? value.get("path") : value);
                if (path != null && (!path.startsWith("$") || path.length() < 2)) {
                    sink.report(Kind.UNWIND, "В $unwind укажите путь к полю массива с префиксом $.");
                }
            }
            case "$set", "$addFields" -> {
                if (update) {
                    MongoMutation.identity(filter, value.get("_id"), sink);
                }
            }
            case "$lookup", "$unionWith" -> check(value.get("pipeline"), false, YamlNode.missing(), NO_WRITES, ignored -> sink);
            case "$facet" -> value.entries().values().forEach(stages ->
                    check(stages, false, YamlNode.missing(), FACET_EXCLUSIONS, ignored -> sink));
            default -> {
                // Другие стадии не интерпретируются.
            }
        }
    }

    private static void group(YamlNode value, Sink sink) {
        if (!value.isMap()) {
            return;
        }
        if (!value.entries().containsKey("_id")) {
            sink.report(Kind.GROUP_KEY, "В $group отсутствует _id. Чтобы сгруппировать все записи, задайте _id: null.");
            return;
        }
        for (Map.Entry<String, YamlNode> field : value.entries().entrySet()) {
            YamlNode result = field.getValue();
            if (field.getKey().equals("_id") || !result.exists()) {
                continue;
            }
            if (field.getKey().contains(".") || field.getKey().startsWith("$")) {
                sink.report(Kind.GROUP_NAME, "Для результата $group задайте простое имя без точек и начального $.");
                return;
            }
            if (!result.isMap() || result.entries().size() != 1
                    || !result.entries().keySet().iterator().next().startsWith("$")) {
                sink.report(Kind.ACCUMULATOR, "Каждое выходное поле $group кроме _id должно использовать "
                        + "один аккумулятор, например $sum или $first.");
                return;
            }
        }
    }
}
