package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlNode.ScalarType;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Kind;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Sink;

import java.util.ArrayList;
import java.util.Map;
import java.util.List;

/** Различия между проекцией курсора, $project, сортировкой и смещениями. */
public final class MongoProjection {
    private static final int MAX_KEYS = 32;

    private MongoProjection() {
    }

    public static void project(YamlNode fields, boolean stage, Sink sink) {
        project(fields, stage, false, sink);
    }

    public static void project(YamlNode fields, boolean stage, boolean unfiltered, Sink sink) {
        if (!fields.isMap()) {
            return;
        }
        if (fields.entries().isEmpty() && stage) {
            sink.report(Kind.EMPTY, "Укажите хотя бы одно поле в $project.");
            return;
        }
        List<Leaf> leaves = new ArrayList<>();
        if (!flatten(fields, "", leaves, sink)) {
            return;
        }
        List<String> paths = leaves.stream().map(Leaf::name).toList();
        if (paths.stream().anyMatch(path -> MongoFields.invalidPath(path) || MongoFields.dollarField(path, "$"))) {
            sink.report(Kind.PATH, "Проверьте пустые сегменты пути и имена с начальным знаком $ в проекции.");
            return;
        }
        long positional = paths.stream().filter(path -> path.endsWith(".$")).count();
        if (positional > 1 || positional == 1 && (stage || unfiltered)
                || paths.stream().anyMatch(path -> path.contains(".$.") || path.startsWith("$.") || path.equals("$"))) {
            sink.report(Kind.POSITIONAL, "Проекция с позиционным $ требует условия отбора элементов массива. "
                    + "Укажите $ только в конце одного пути в find.");
            return;
        }
        if (MongoFields.collision(paths)) {
            sink.report(Kind.COLLISION, "В проекцию одновременно входят документ и его часть "
                    + "или один путь задан дважды. Выберите один уровень.");
            return;
        }
        boolean include = false;
        boolean exclude = false;
        for (Leaf leaf : leaves) {
            YamlNode value = leaf.value();
            if (!value.exists() || leaf.name().equals("_id")) {
                continue;
            }
            if (value.get("$slice").exists()) {
                if (invalidSlice(value.get("$slice"), stage)) {
                    sink.report(Kind.SLICE, stage ? "Выражение $slice принимает массив из двух или трёх аргументов."
                            : "В проекции find для $slice укажите число или пару из смещения и положительного размера.");
                    continue;
                }
                if (!stage) {
                    continue;
                }
            }
            if (!stage && value.get("$meta").exists()) {
                continue;
            }
            if (value.scalarType() == ScalarType.BOOLEAN && value.is("false")
                    || Long.valueOf(0).equals(MongoFields.integer(value))) {
                exclude = true;
            } else {
                include = true;
            }
        }
        if (include && exclude) {
            sink.report(Kind.PROJECTION, "В одной проекции совмещены включение и исключение полей. "
                    + "Исключение _id допустимо отдельно.");
        }
    }

    /** Вложенное {address:{city:1}} занимает только путь address.city. */
    private static boolean flatten(YamlNode fields, String prefix, List<Leaf> leaves, Sink sink) {
        for (Map.Entry<String, YamlNode> entry : fields.entries().entrySet()) {
            if (leaves.size() >= 4096 || prefix.length() + entry.getKey().length() > 4096) {
                return false;
            }
            YamlNode value = entry.getValue();
            String path = prefix + entry.getKey();
            if (value.isMap() && value.entries().isEmpty()) {
                sink.report(Kind.EMPTY, "Вложенная проекция не должна быть пустой.");
                return false;
            }
            if (value.isMap() && value.entries().keySet().stream().noneMatch(key -> key.startsWith("$"))) {
                if (!flatten(value, path + ".", leaves, sink)) {
                    return false;
                }
            } else {
                leaves.add(new Leaf(path, value));
            }
        }
        return true;
    }

    private static boolean invalidSlice(YamlNode slice, boolean stage) {
        if (stage) {
            return !slice.isList() || slice.items().size() < 2 || slice.items().size() > 3;
        }
        if (!slice.isList()) {
            return MongoFields.knownScalar(slice) && slice.scalarType() != ScalarType.NUMBER;
        }
        if (slice.items().size() != 2) {
            return true;
        }
        Long count = MongoFields.integer(slice.items().get(1));
        return count != null && count <= 0;
    }

    public record Leaf(String name, YamlNode value) {
    }

    public static void sort(YamlNode fields, boolean stage, Sink sink) {
        if (!fields.isMap() || tooManyKeys(fields, sink)) {
            return;
        }
        if (stage && fields.entries().isEmpty()) {
            sink.report(Kind.EMPTY, "В $sort отсутствует поле сортировки.");
            return;
        }
        for (Map.Entry<String, YamlNode> entry : fields.entries().entrySet()) {
            if (MongoFields.invalidPath(entry.getKey()) || MongoFields.dollarField(entry.getKey(), "")) {
                sink.report(Kind.PATH, "Недопустимый путь сортировки. Проверьте разделители и начальный знак $.");
                return;
            }
            YamlNode value = entry.getValue();
            Long order = MongoFields.integer(value);
            if (MongoFields.knownScalar(value) && (order == null || order != 1 && order != -1)) {
                sink.report(Kind.SORT, "Для направления сортировки MongoDB ожидает 1 или -1. "
                        + "Выражения метаданных задаются отдельно через $meta.");
                return;
            }
        }
    }

    public static boolean tooManyKeys(YamlNode fields, Sink sink) {
        int count = fields.entries().size();
        if (count > MAX_KEYS) {
            sink.report(Kind.KEYS, "Задано " + count + " ключей. Максимальное число ключей равно " + MAX_KEYS + ".");
            return true;
        }
        return false;
    }

    public static void window(String name, YamlNode value, boolean stage, boolean materialized, Sink sink) {
        Long amount = MongoFields.integer(value);
        if (!MongoFields.knownScalar(value)) {
            return;
        }
        if (stage) {
            if (name.equals("$limit") && (amount == null || amount <= 0)) {
                sink.report(Kind.LIMIT, "В $limit должно быть положительное целое число.");
            } else if (name.equals("$skip") && (amount == null || amount < 0)) {
                sink.report(Kind.SKIP, "В $skip ожидается целое число, не меньшее нуля.");
            }
        } else if (amount != null && name.equals("skip") && amount < 0) {
            sink.report(Kind.IGNORED_SKIP, "Java-драйвер не передаст отрицательное смещение. Проверьте номер страницы.");
        } else if (amount != null && name.equals("limit") && amount == 0 && materialized) {
            sink.report(Kind.UNBOUNDED, "limit(0) снимает ограничение курсора. Проверьте размер результата до загрузки в память.");
        }
    }
}
