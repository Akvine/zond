package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlNode.ScalarType;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Kind;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Sink;

import java.util.Map;
import java.util.Set;

/** Проверяются только позиции операторов фильтра. Выражения $expr, геометрия и пользовательские данные не смешиваются. */
public final class MongoFilter {
    private static final Set<String> LOGICAL = Set.of("$and", "$or", "$nor");
    private static final Set<String> ROOT = Set.of("$and", "$or", "$nor", "$text", "$where", "$expr",
            "$jsonSchema", "$comment", "$sampleRate", "$isolated", "$alwaysTrue", "$alwaysFalse");
    private static final Set<String> ARRAYS = Set.of("$in", "$nin", "$all");
    private static final Set<String> TYPES = Set.of("double", "string", "object", "array", "binData", "undefined",
            "objectId", "bool", "date", "null", "regex", "dbPointer", "javascript", "symbol", "javascriptWithScope",
            "int", "timestamp", "long", "decimal", "minKey", "maxKey", "number");
    private static final Set<String> FIELD_OPERATORS = Set.of("$eq", "$gt", "$gte", "$lt", "$lte", "$ne", "$in",
            "$nin", "$all", "$elemMatch", "$exists", "$type", "$mod", "$regex", "$options", "$not", "$size",
            "$geoIntersects", "$geoWithin", "$near", "$nearSphere", "$within", "$maxDistance", "$minDistance",
            "$bitsAllClear", "$bitsAllSet", "$bitsAnyClear", "$bitsAnySet");

    private MongoFilter() {
    }

    public static void check(YamlNode query, Sink sink) {
        for (Map.Entry<String, YamlNode> entry : query.entries().entrySet()) {
            String name = entry.getKey();
            YamlNode value = entry.getValue();
            if (!value.exists()) {
                continue;
            }
            if (LOGICAL.contains(name)) {
                if (!value.isList() || value.items().isEmpty()
                        || value.items().stream().anyMatch(node -> node.exists() && !node.isMap())) {
                    sink.report(Kind.LOGICAL_FILTER, name + " требует непустой массив документов с условиями.");
                } else {
                    value.items().forEach(condition -> check(condition, sink));
                }
            } else if (!name.startsWith("$")) {
                conditions(value, sink);
            } else if (FIELD_OPERATORS.contains(name) || MongoMutation.modifier(name) || name.equals("$geometry")) {
                sink.report(Kind.FILTER_SCOPE, "Оператор фильтра помещён на верхний уровень вне условия по полю.");
            } else if (MongoOperators.confused(name, ROOT)) {
                sink.report(Kind.FILTER_OPERATOR, "Проверьте написание оператора верхнего уровня фильтра MongoDB.");
            }
        }
    }

    private static void conditions(YamlNode object, Sink sink) {
        for (Map.Entry<String, YamlNode> entry : object.entries().entrySet()) {
            String op = entry.getKey();
            YamlNode argument = entry.getValue();
            if (!op.startsWith("$") || !argument.exists()) {
                continue;
            }
            if (ROOT.contains(op)) {
                sink.report(Kind.FILTER_SCOPE, "Логический оператор или выражение применены внутри условия по полю.");
            } else if (ARRAYS.contains(op)) {
                membership(op, argument, sink);
            } else if (op.equals("$mod")) {
                modulo(argument, sink);
            } else if (op.equals("$options")) {
                options(object, argument, sink);
            } else if (op.equals("$size")) {
                Long size = MongoFields.integer(argument);
                if (size == null || size < 0 || size > Integer.MAX_VALUE) {
                    sink.report(Kind.SIZE, "Размер массива в $size должен быть неотрицательным целым числом.");
                }
            } else if (op.equals("$regex") && MongoFields.knownScalar(argument)
                    && argument.scalarType() != ScalarType.STRING) {
                sink.report(Kind.REGEX, "В $regex ожидается строка или регулярное выражение.");
            } else if (op.equals("$type") && invalidType(argument)) {
                sink.report(Kind.TYPE, "Проверьте псевдоним или номер типа BSON в $type.");
            } else if (op.equals("$not")) {
                if (!argument.isMap() || argument.entries().isEmpty()
                        || argument.entries().keySet().stream().anyMatch(key -> !key.startsWith("$"))) {
                    sink.report(Kind.NOT, "В фильтре $not ожидает документ с оператором или регулярное выражение.");
                } else {
                    conditions(argument, sink);
                }
            } else if (op.equals("$elemMatch")) {
                element(argument, sink);
            } else if (unknown(op)) {
                sink.report(Kind.FILTER_OPERATOR, "Неизвестный оператор фильтра MongoDB. Проверьте имя и область применения.");
            }
        }
    }

    private static void element(YamlNode argument, Sink sink) {
        if (!argument.isMap()) {
            sink.report(Kind.ELEMENT, "В $elemMatch укажите документ с условиями для одного элемента массива.");
        } else if (argument.entries().keySet().stream().anyMatch(FIELD_OPERATORS::contains)) {
            conditions(argument, sink);
        } else {
            check(argument, sink);
        }
    }

    private static void membership(String op, YamlNode argument, Sink sink) {
        if (!argument.isList() || argument.items().stream().flatMap(item -> item.entries().keySet().stream())
                .anyMatch(key -> FIELD_OPERATORS.contains(key) && !(op.equals("$all") && key.equals("$elemMatch")))) {
            sink.report(Kind.MEMBERSHIP, op + " ожидает массив значений. Операторы сравнения задавайте отдельно.");
        }
    }

    private static void modulo(YamlNode argument, Sink sink) {
        if (argument.items().size() != 2 || argument.items().stream().anyMatch(MongoFilter::notNumeric)
                || Long.valueOf(0).equals(MongoFields.integer(argument.items().get(0)))) {
            sink.report(Kind.MOD, "В фильтре $mod нужны два числа, первое из которых задаёт ненулевой делитель.");
        }
    }

    private static boolean notNumeric(YamlNode node) {
        return MongoFields.knownScalar(node) && node.scalarType() != ScalarType.NUMBER;
    }

    private static void options(YamlNode object, YamlNode argument, Sink sink) {
        if (!object.entries().containsKey("$regex") || MongoFields.knownScalar(argument)
                && (argument.scalarType() != ScalarType.STRING
                || argument.text().chars().anyMatch(flag -> "imsxu".indexOf(flag) < 0))) {
            sink.report(Kind.REGEX, "Параметр $options требует $regex и строки из допустимых флагов i, m, s, x, u.");
        }
    }

    private static boolean invalidType(YamlNode value) {
        if (value.isList()) {
            return value.items().isEmpty() || value.items().stream().anyMatch(MongoFilter::invalidType);
        }
        if (value.scalarType() == ScalarType.STRING) {
            return !TYPES.contains(value.text());
        }
        if (value.scalarType() == ScalarType.NUMBER) {
            Long type = MongoFields.integer(value);
            return type == null || type != -1 && type != 127 && (type < 1 || type > 19);
        }
        return false;
    }

    private static boolean unknown(String op) {
        return !FIELD_OPERATORS.contains(op) && MongoOperators.confused(op, FIELD_OPERATORS);
    }
}
