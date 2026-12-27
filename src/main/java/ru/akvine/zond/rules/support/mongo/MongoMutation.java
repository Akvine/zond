package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlNode.ScalarType;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Kind;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Sink;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Разделяет полную замену, модификаторы полей и обновление через конвейер. */
public final class MongoMutation {
    private static final Set<String> MODIFIERS = Set.of("$currentDate", "$inc", "$min", "$max", "$mul", "$rename",
            "$set", "$setOnInsert", "$unset", "$addToSet", "$pop", "$pull", "$push", "$pullAll", "$bit");
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z][a-zA-Z0-9]*");
    private static final Pattern POSITIONAL = Pattern.compile("\\$\\[([^\\]]+)]");

    private MongoMutation() {
    }

    public static boolean modifier(String name) {
        return MODIFIERS.contains(name);
    }

    public static void replace(YamlNode filter, YamlNode value, Sink sink) {
        if (value.entries().keySet().stream().anyMatch(key -> key.startsWith("$"))) {
            sink.report(Kind.REPLACE, "В replaceOne и findOneAndReplace требуется документ без операторов обновления.");
        } else {
            identity(filter, value.get("_id"), sink);
        }
    }

    public static void update(YamlNode filter, YamlNode value, YamlNode options, Sink sink) {
        if (value.isList()) {
            MongoPipeline.check(value, true, filter, sink);
            return;
        }
        if (!value.isMap()) {
            return;
        }
        Map<String, YamlNode> operations = value.entries();
        if (operations.isEmpty() || operations.keySet().stream().anyMatch(key -> !key.startsWith("$"))) {
            sink.report(Kind.UPDATE, "Для изменения полей оберните документ в оператор, например $set. "
                    + "Для полной замены проверьте replaceOne.");
            return;
        }
        if (operations.size() == 1 && operations.containsKey("$setOnInsert") && options.isMap()
                && (!options.entries().containsKey("upsert") || options.get("upsert").is("false"))) {
            sink.report(Kind.INSERT_ONLY, "$setOnInsert применяется только при вставке через upsert. "
                    + "В таком виде операция не изменит ни один документ.");
        }
        List<String> paths = new ArrayList<>();
        boolean known = true;
        for (Map.Entry<String, YamlNode> operation : operations.entrySet()) {
            String name = operation.getKey();
            if (!MODIFIERS.contains(name) && MongoOperators.confused(name, MODIFIERS)) {
                sink.report(Kind.MODIFIER, "Проверьте имя модификатора изменения документа MongoDB.");
                continue;
            }
            if (MODIFIERS.contains(name) && operation.getValue().exists() && !operation.getValue().isMap()) {
                sink.report(Kind.MODIFIER, name + " принимает документ из путей полей и их значений.");
                known = false;
                continue;
            }
            known &= operation.getValue().isMap();
            for (Map.Entry<String, YamlNode> field : operation.getValue().entries().entrySet()) {
                String path = field.getKey();
                YamlNode argument = field.getValue();
                paths.add(path);
                if (name.equals("$rename") && MongoFields.string(argument) != null) {
                    String target = argument.text();
                    if (path.equals(target) || MongoFields.prefix(path, target) || MongoFields.prefix(target, path)) {
                        sink.report(Kind.RENAME, "Исходное и целевое поля $rename должны иметь непересекающиеся пути.");
                        continue;
                    }
                    paths.add(target);
                }
                checkValue(name, path, argument, filter, sink);
            }
        }
        if (MongoFields.collision(paths)) {
            sink.report(Kind.OVERLAP, "Одно обновление меняет совпадающие или вложенные поля. "
                    + "Устраните пересечение путей или разделите действия на стадии.");
        }
        if (known && options.isMap()) {
            arrayFilters(paths, options, sink);
        }
    }

    private static void checkValue(String op, String path, YamlNode value, YamlNode filter, Sink sink) {
        MongoUpdateValues.check(op, value, sink);
        if (MongoFields.invalidPath(path) || path.startsWith("$")) {
            sink.report(Kind.PATH, "Проверьте пустые сегменты и начальный знак $ в пути обновления.");
        } else if (op.equals("$rename") && value.text().equals("_id")
                || path.startsWith("_id.") && op.equals("$set") && MongoFields.knownScalar(filter.get("_id"))) {
            sink.report(Kind.IDENTITY, "Обновление записывает новое значение в _id или его скалярную часть.");
        } else if (op.equals("$set") && path.equals("_id")) {
            identity(filter, value, sink);
        } else if (path.equals("_id") && (op.equals("$unset") || op.equals("$rename"))) {
            sink.report(Kind.IDENTITY, "Изменение удаляет или переименовывает неизменяемое поле _id.");
        } else if ((op.equals("$inc") || op.equals("$mul")) && MongoFields.knownScalar(value)
                && value.scalarType() != ScalarType.NUMBER) {
            sink.report(Kind.NUMERIC, "В " + op + " требуется число. Проверьте тип значения, переданного драйверу.");
        } else if (op.equals("$currentDate") && value.exists() && invalidDate(value)) {
            sink.report(Kind.CURRENT_DATE, "$currentDate принимает true или документ с $type, равным date либо timestamp.");
        }
    }

    private static boolean invalidDate(YamlNode value) {
        if (!value.isMap()) {
            return value.scalarType() != ScalarType.BOOLEAN || !value.is("true");
        }
        YamlNode type = value.get("$type");
        return !value.entries().containsKey("$type") || type.exists()
                && !type.text().equals("date") && !type.text().equals("timestamp");
    }

    public static void identity(YamlNode filter, YamlNode replacement, Sink sink) {
        YamlNode id = filter.get("_id");
        if (id.isMap()) {
            id = id.get("$eq");
        }
        if (!MongoFields.knownScalar(id) || !MongoFields.knownScalar(replacement)
                || replacement.text().startsWith("$")) {
            return;
        }
        if (id.scalarType() == replacement.scalarType() && id.text().equals(replacement.text())) {
            return;
        }
        if (id.scalarType() == ScalarType.NUMBER && replacement.scalarType() == ScalarType.NUMBER
                && (MongoFields.integer(id) == null || MongoFields.integer(replacement) == null
                || MongoFields.integer(id).equals(MongoFields.integer(replacement)))) {
            return;
        }
        sink.report(Kind.IDENTITY, "Ключ _id в условии и новое значение отличаются. Изменять _id документа нельзя.");
    }

    private static void arrayFilters(List<String> paths, YamlNode options, Sink sink) {
        Set<String> expected = new HashSet<>();
        for (String path : paths) {
            Matcher matcher = POSITIONAL.matcher(path);
            while (matcher.find()) {
                expected.add(matcher.group(1));
            }
        }
        Set<String> supplied = new HashSet<>();
        YamlNode filters = options.get("arrayFilters");
        if (options.entries().containsKey("arrayFilters") && !filters.isList()) {
            return;
        }
        for (YamlNode condition : filters.items()) {
            Set<String> ids = new HashSet<>();
            if (!collectIds(condition, ids, sink)) {
                return;
            }
            if (ids.size() != 1 || !supplied.add(ids.iterator().next())) {
                sink.report(Kind.ARRAY_FILTER, "Каждый arrayFilter должен однозначно задавать свой идентификатор.");
                return;
            }
        }
        if (!expected.equals(supplied) || expected.stream().anyMatch(name -> !IDENTIFIER.matcher(name).matches())) {
            sink.report(Kind.ARRAY_FILTER, "Имена из $[identifier] должны совпадать с arrayFilters, начинаться "
                    + "со строчной латинской буквы и содержать только буквы и цифры.");
        }
    }

    private static boolean collectIds(YamlNode condition, Set<String> ids, Sink sink) {
        if (!condition.isMap()) {
            return false;
        }
        for (Map.Entry<String, YamlNode> entry : condition.entries().entrySet()) {
            String name = entry.getKey();
            if (name.equals("$or") || name.equals("$and") || name.equals("$nor")) {
                YamlNode terms = entry.getValue();
                if (!terms.exists()) {
                    return false;
                }
                if (!terms.isList() || terms.items().isEmpty()) {
                    sink.report(Kind.LOGICAL_FILTER, name + " в arrayFilters требует непустой массив условий.");
                    return false;
                }
                for (YamlNode term : terms.items()) {
                    if (!collectIds(term, ids, sink)) {
                        return false;
                    }
                }
            } else if (name.startsWith("$")) {
                return false;
            } else {
                int dot = name.indexOf('.');
                ids.add(dot < 0 ? name : name.substring(0, dot));
            }
        }
        return true;
    }
}
