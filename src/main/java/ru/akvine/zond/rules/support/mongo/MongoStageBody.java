package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlNode.ScalarType;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Kind;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Sink;

import java.util.List;
import java.util.Set;

/** Проверка структуры стадии до анализа её операторов. */
public final class MongoStageBody {
    private static final Set<String> DOCUMENTS = Set.of("$project", "$match", "$sort", "$group", "$lookup",
            "$set", "$addFields", "$facet", "$bucket", "$bucketAuto", "$setWindowFields");

    private MongoStageBody() {
    }

    public static boolean valid(String name, YamlNode value, Sink sink) {
        if (!value.exists()) {
            return false;
        }
        if (DOCUMENTS.contains(name) && !value.isMap()) {
            sink.report(Kind.STAGE_BODY, name + " ожидает документ.");
            return false;
        }
        switch (name) {
            case "$sample" -> sample(value, sink);
            case "$unset" -> unset(value, sink);
            case "$replaceRoot" -> {
                if (!value.entries().containsKey("newRoot")) {
                    sink.report(Kind.STAGE_BODY, "Для $replaceRoot укажите выражение в поле newRoot.");
                }
            }
            case "$facet" -> {
                if (value.entries().isEmpty() || value.entries().values().stream()
                        .anyMatch(stage -> stage.exists() && !stage.isList())) {
                    sink.report(Kind.STAGE_BODY, "В $facet укажите имена результатов и соответствующие массивы стадий.");
                }
            }
            case "$count" -> {
                if (MongoFields.string(value) == null) {
                    sink.report(Kind.COUNT, "В $count ожидается строковое имя выходного поля.");
                }
            }
            default -> {
            }
        }
        return true;
    }

    private static void unset(YamlNode value, Sink sink) {
        List<YamlNode> paths = value.isList() ? value.items() : List.of(value);
        if (paths.isEmpty() || paths.stream().anyMatch(path -> path.exists() && MongoFields.string(path) == null)) {
            sink.report(Kind.STAGE_BODY, "Стадия $unset принимает путь или непустой массив строковых путей.");
        } else if (paths.stream().anyMatch(path -> path.exists() && MongoFields.invalidPath(path.text()))) {
            sink.report(Kind.PATH, "В пути $unset обнаружен пустой сегмент.");
        }
    }

    private static void sample(YamlNode value, Sink sink) {
        YamlNode size = value.get("size");
        Long count = MongoFields.integer(size);
        if (!value.entries().containsKey("size") || size.exists()
                && (size.scalarType() != ScalarType.NUMBER || count != null && count < 0)) {
            sink.report(Kind.SAMPLE, "В $sample укажите числовой параметр size без отрицательного знака.");
        }
    }
}
