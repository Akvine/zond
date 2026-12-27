package ru.akvine.zond.rules.support.mongo;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlNode.ScalarType;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Kind;
import ru.akvine.zond.rules.support.mongo.MongoChecks.Sink;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Прогноз отдельной стадии SORT только для явно выбранного числового B-tree индекса.
 * Использованное направление сканирования одно для всего составного ключа. */
public final class MongoSortPlan {
    private static final Set<String> RANGE = Set.of("$gt", "$gte", "$lt", "$lte");

    private MongoSortPlan() {
    }

    public static void check(YamlNode query, YamlNode order, YamlNode hint, Sink sink) {
        if (!query.isMap() || !orderedKeys(order) || !orderedKeys(hint)) {
            return;
        }
        Map<String, Boolean> bounds = new HashMap<>();
        if (!bounds(query, bounds)) {
            return;
        }
        // Без условия по ведущему полю принудительный обход может получить полные границы
        // MinKey..MaxKey и отфильтровать остальные равенства уже после извлечения документов.
        Set<String> fixed = new HashSet<>();
        if (bounds.containsKey(hint.entries().keySet().iterator().next())) {
            for (String key : hint.entries().keySet()) {
                if (Boolean.TRUE.equals(bounds.get(key))) {
                    fixed.add(key);
                }
            }
        }
        List<String> keys = hint.entries().keySet().stream().filter(key -> !fixed.contains(key)).toList();
        int position = 0;
        int direction = 0;
        for (String field : order.entries().keySet()) {
            if (fixed.contains(field)) {
                continue;
            }
            if (position == keys.size() || !field.equals(keys.get(position++))) {
                report(sink);
                return;
            }
            int next = order.get(field).text().equals(hint.get(field).text()) ? 1 : -1;
            if (direction != 0 && direction != next) {
                report(sink);
                return;
            }
            direction = next;
        }
    }

    private static boolean orderedKeys(YamlNode keys) {
        if (keys.entries().isEmpty() || keys.entries().size() > 32) {
            return false;
        }
        for (Map.Entry<String, YamlNode> entry : keys.entries().entrySet()) {
            String name = entry.getKey();
            YamlNode value = entry.getValue();
            if (name.contains("$") || MongoFields.invalidPath(name) || value.scalarType() != ScalarType.NUMBER
                    || !value.text().equals("1") && !value.text().equals("-1")) {
                return false;
            }
        }
        return true;
    }

    private static boolean bounds(YamlNode query, Map<String, Boolean> result) {
        for (Map.Entry<String, YamlNode> entry : query.entries().entrySet()) {
            String field = entry.getKey();
            YamlNode value = entry.getValue();
            if (field.equals("$and") && value.isList() && !value.items().isEmpty()) {
                for (YamlNode term : value.items()) {
                    if (!term.isMap() || !bounds(term, result)) {
                        return false;
                    }
                }
            } else if (field.startsWith("$") || !value.exists()) {
                return false;
            } else if (MongoFields.knownScalar(value) || value.entries().size() == 1
                    && MongoFields.knownScalar(value.get("$eq"))) {
                if (result.putIfAbsent(field, true) != null) {
                    return false;
                }
            } else if (!value.entries().isEmpty() && RANGE.containsAll(value.entries().keySet())
                    && value.entries().values().stream().allMatch(MongoFields::knownScalar)
                    && !Boolean.TRUE.equals(result.get(field))) {
                result.put(field, false);
            } else {
                // В частности, $in допускает слияние нескольких уже упорядоченных проходов.
                return false;
            }
        }
        return true;
    }

    private static void report(Sink sink) {
        sink.report(Kind.BLOCKING_SORT, "После учёта равенств порядок sort не совпадает с префиксом индекса "
                + "из hint ни в прямом, ни в обратном направлении. Проверьте стадию SORT через explain "
                + "и расположение диапазонных полей.");
    }
}
