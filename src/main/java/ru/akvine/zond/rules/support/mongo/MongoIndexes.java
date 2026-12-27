package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlNode.ScalarType;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Kind;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Sink;

import java.util.Set;

/** Правила индексов проверяют только известные параметры. Тип поля по одному имени не угадывается. */
public final class MongoIndexes {
    private static final Set<String> SPECIAL = Set.of("text", "hashed", "2d", "2dsphere", "2dsphere_bucket",
            "columnstore", "geoHaystack", "vector");

    private MongoIndexes() {
    }

    public static void check(YamlNode keys, YamlNode options, Sink sink) {
        if (!keys.isMap() || MongoProjection.tooManyKeys(keys, sink)) {
            return;
        }
        if (keys.entries().isEmpty() || keys.entries().values().stream().anyMatch(MongoIndexes::invalidKey)) {
            sink.report(Kind.INDEX, "Укажите непустой набор полей с ненулевым числом или известным типом индекса.");
            return;
        }
        if (!special(keys, options, sink)) {
            return;
        }
        long hashed = keys.entries().values().stream().filter(key -> key.text().equals("hashed")).count();
        if (hashed > 1) {
            sink.report(Kind.DOUBLE_HASH, "В составном индексе MongoDB допустимо только одно поле hashed.");
        }
        if (hashed > 0 && options.get("unique").is("true")) {
            sink.report(Kind.UNIQUE_HASH, "Для hashed нельзя включать unique. Уникальность исходного значения "
                    + "проверяется отдельным индексом.");
        }
        if (options.get("sparse").is("true") && options.get("partialFilterExpression").isMap()) {
            sink.report(Kind.PARTIAL, "У индекса одновременно заданы sparse и partialFilterExpression. "
                    + "Оставьте одно условие отбора документов.");
        }
        YamlNode ttl = options.get("expireAfterSeconds");
        if (ttl.exists()) {
            if (keys.entries().size() != 1 || keys.entries().containsKey("_id")) {
                sink.report(Kind.TTL_KEY, "Для TTL требуется отдельный индекс по одному полю с датой. "
                        + "Назначать срок жизни индексу _id нельзя.");
            }
            Long seconds = MongoFields.integer(ttl);
            if (seconds != null && (seconds < 0 || seconds > Integer.MAX_VALUE)) {
                sink.report(Kind.TTL_RANGE, "Срок жизни индекса после перевода в секунды выходит за диапазон "
                        + "от 0 до 2147483647.");
            }
        }
    }

    private static boolean special(YamlNode keys, YamlNode options, Sink sink) {
        for (String path : keys.entries().keySet()) {
            if (MongoFields.invalidPath(path) || MongoFields.dollarField(path, "$**")
                    || path.contains("$**.")) {
                sink.report(Kind.PATH, "Проверьте сегменты и положение $** в пути ключа индекса.");
                return false;
            }
        }
        boolean wildcard = keys.entries().entrySet().stream().anyMatch(entry ->
                (entry.getKey().equals("$**") || entry.getKey().endsWith(".$**"))
                        && entry.getValue().scalarType() == ScalarType.NUMBER);
        if (wildcard && (options.get("unique").is("true") || options.get("sparse").is("true"))) {
            sink.report(Kind.INDEX_OPTION, "Параметры unique и sparse несовместимы с wildcard-индексом.");
        }
        if (keys.entries().size() == 1 && keys.entries().containsKey("_id")) {
            YamlNode key = keys.get("_id");
            if (key.scalarType() == ScalarType.NUMBER && !Long.valueOf(1).equals(MongoFields.integer(key))
                    || options.get("sparse").is("true") || options.get("partialFilterExpression").isMap()) {
                sink.report(Kind.INDEX_OPTION, "Проверьте направление и параметры индекса _id. "
                        + "MongoDB создаёт его для всех документов по возрастанию.");
            }
        }
        long types = keys.entries().values().stream().map(YamlNode::text).filter(SPECIAL::contains)
                .distinct().limit(2).count();
        if (types > 1 || wildcard && types > 0) {
            sink.report(Kind.INDEX_PLUGIN, "Разные специальные типы индексов необходимо задавать по отдельности.");
        }
        return true;
    }

    private static boolean invalidKey(YamlNode key) {
        if (!MongoFields.knownScalar(key)) {
            return false;
        }
        return key.scalarType() == ScalarType.NUMBER
                ? Long.valueOf(0).equals(MongoFields.integer(key))
                : !SPECIAL.contains(key.text());
    }
}
