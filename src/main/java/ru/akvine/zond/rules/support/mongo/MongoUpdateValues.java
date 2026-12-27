package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Kind;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Sink;

import java.util.Set;

/** Формы аргументов модификаторов. Тип существующего поля в коллекции здесь неизвестен. */
public final class MongoUpdateValues {
    private static final Set<String> BIT_OPERATIONS = Set.of("and", "or", "xor");

    private MongoUpdateValues() {
    }

    public static void check(String operator, YamlNode value, Sink sink) {
        if (!value.exists()) {
            return;
        }
        switch (operator) {
            case "$pop" -> {
                Long end = MongoFields.integer(value);
                if (MongoFields.knownScalar(value) && (end == null || end != -1 && end != 1)) {
                    sink.report(Kind.ARRAY_MODIFIER, "Для $pop выберите первый (-1) или последний (1) элемент.");
                }
            }
            case "$pullAll" -> {
                if (!value.isList()) {
                    sink.report(Kind.ARRAY_MODIFIER, "В $pullAll ожидается массив удаляемых значений.");
                }
            }
            case "$addToSet", "$push" -> each(operator, value, sink);
            case "$bit" -> {
                if (!value.isMap() || value.entries().isEmpty()
                        || !BIT_OPERATIONS.containsAll(value.entries().keySet())
                        || value.entries().values().stream().anyMatch(MongoUpdateValues::notInteger)) {
                    sink.report(Kind.BIT, "В $bit задайте and, or или xor с целочисленной маской.");
                }
            }
            default -> {
            }
        }
    }

    private static void each(String operator, YamlNode value, Sink sink) {
        if (!value.entries().containsKey("$each")) {
            return;
        }
        YamlNode items = value.get("$each");
        if (items.exists() && !items.isList()) {
            sink.report(Kind.ARRAY_MODIFIER, "Модификатор $each принимает массив элементов.");
        } else if (operator.equals("$push") && (notInteger(value.get("$position"))
                || notInteger(value.get("$slice")))) {
            sink.report(Kind.ARRAY_MODIFIER, "При обновлении массива для $position и $slice укажите целые числа.");
        } else if (operator.equals("$addToSet") && value.entries().size() > 1) {
            sink.report(Kind.ARRAY_MODIFIER, "В $addToSet укажите $each без дополнительных модификаторов $push.");
        }
    }

    private static boolean notInteger(YamlNode value) {
        return MongoFields.knownScalar(value) && MongoFields.integer(value) == null;
    }
}
