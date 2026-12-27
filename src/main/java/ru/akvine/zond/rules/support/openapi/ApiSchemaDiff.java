package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.openapi.OpenApiCompatibility.Kind;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Для входа отправителем остаётся старый клиент. Для ответа данные производит уже новый сервер. */
public final class ApiSchemaDiff {
    private static final int MAX_DEPTH = 24;
    private static final int MAX_PAIRS = 4096;
    private static final int MAX_LABEL = 512;

    public record Pair(YamlNode before, YamlNode after) {
    }

    private final ApiDocument before;
    private final ApiDocument after;
    private final ApiSchemaProjection former;
    private final ApiSchemaProjection current;
    private final OpenApiCompatibility differences;
    private int remaining = 200_000;
    private final boolean request;
    private final Set<Pair> visited = new HashSet<>();

    public ApiSchemaDiff(ApiDocument before, ApiDocument after, OpenApiCompatibility differences, boolean request) {
        this.before = before;
        this.after = after;
        former = new ApiSchemaProjection(before);
        current = new ApiSchemaProjection(after);
        this.differences = differences;
        this.request = request;
    }

    public void compare(YamlNode oldSchema, YamlNode newSchema, String label) {
        compare(oldSchema, newSchema, label, 0);
    }

    private void compare(YamlNode oldSchema, YamlNode newSchema, String label, int depth) {
        if (remaining < 0 || depth > MAX_DEPTH || visited.size() >= MAX_PAIRS || label.length() > MAX_LABEL) {
            return;
        }
        YamlNode oldValue = former.project(oldSchema);
        YamlNode newValue = current.project(newSchema);
        if (!ApiSchemaBounds.simple(oldValue) || !ApiSchemaBounds.simple(newValue)
                || !visited.add(new Pair(oldValue, newValue))) {
            return;
        }
        YamlNode sent = request ? oldValue : newValue;
        YamlNode accepted = request ? newValue : oldValue;
        remaining -= work(sent) + work(accepted);
        if (remaining < 0) {
            return;
        }
        String reason = ApiSchemaBounds.mismatch(sent, accepted);
        if (!reason.isEmpty()) {
            mismatch(newValue, label, reason);
            return;
        }
        if (allows(sent, "object")) {
            required(sent, accepted, newValue, label);
            properties(oldValue, newValue, label, depth);
            if (ApiSchemaBounds.permits(sent, "maxProperties", sent.get("required").items().size() + 1)) {
                elements(oldValue, newValue, "additionalProperties", label + ".*", depth);
            }
        }
        if (allows(sent, "array") && ApiSchemaBounds.permits(sent, "maxItems", 1)) {
            elements(oldValue, newValue, "items", label + "[]", depth);
        }
    }

    private int work(YamlNode node) {
        return 1 + node.get("properties").entries().size() + node.get("required").items().size()
                + node.get("enum").items().size();
    }

    private boolean allows(YamlNode node, String name) {
        YamlNode type = node.get("type");
        return !node.get("const").exists() && !node.get("enum").exists()
                && (!type.exists() || type.is(name) || type.items().stream().anyMatch(value -> value.is(name)));
    }

    private void elements(YamlNode oldValue, YamlNode newValue, String key, String label, int depth) {
        YamlNode sent = (request ? oldValue : newValue).get(key);
        YamlNode accepted = (request ? newValue : oldValue).get(key);
        if (!accepted.exists() || accepted.is("true") || sent.is("false")) {
            return;
        }
        if (sent.get("$ref").exists() && !(request ? former : current).project(sent).exists()) {
            return;
        }
        if (accepted.is("false")) {
            mismatch(newValue, label, key.equals("items") ? "получатель ожидает пустой массив"
                    : "получатель запрещает дополнительные поля");
            return;
        }
        YamlNode values = sent.exists() ? sent : YamlNode.map((request ? oldValue : newValue).line(), Map.of());
        compare(request ? values : accepted, request ? accepted : values, label, depth + 1);
    }

    private void properties(YamlNode oldValue, YamlNode newValue, String label, int depth) {
        Map<String, YamlNode> previous = oldValue.get("properties").entries();
        Map<String, YamlNode> current = newValue.get("properties").entries();
        for (Map.Entry<String, YamlNode> field : previous.entrySet()) {
            String name = field.getKey();
            YamlNode oldField = field.getValue();
            YamlNode newField = current.get(name);
            if (newField == null) {
                if (request && oldValue.get("additionalProperties").is("false")
                        && newValue.get("additionalProperties").is("false") && !ignored(before, oldField)) {
                    mismatch(newValue, label + "." + name, "раньше поле было разрешено, теперь дополнительные поля запрещены");
                }
            } else if (!ignored(before, oldField) && !ignored(after, newField)) {
                compare(oldField, newField, label + "." + name, depth + 1);
            }
        }
        if (!request && oldValue.get("additionalProperties").is("false")
                && newValue.get("additionalProperties").is("false")) {
            for (Map.Entry<String, YamlNode> entry : current.entrySet()) {
                if (!previous.containsKey(entry.getKey()) && !ignored(after, entry.getValue())) {
                    mismatch(entry.getValue(), label + "." + entry.getKey(),
                            "прежняя схема ответа запрещает дополнительные поля");
                }
            }
        }
    }

    private void mismatch(YamlNode site, String label, String reason) {
        differences.add(after, request ? Kind.REQUEST : Kind.RESPONSE, site, label + " — " + reason);
    }

    private void required(YamlNode sent, YamlNode accepted, YamlNode updated, String label) {
        if (accepted.get("required").items().isEmpty()) {
            return;
        }
        ApiDocument receiver = request ? after : before;
        ApiDocument sender = request ? before : after;
        Set<String> supplied = new HashSet<>();
        for (YamlNode name : sent.get("required").items()) {
            if (!ignored(sender, sent.get("properties").get(name.text()))) {
                supplied.add(name.text());
            }
        }
        for (YamlNode name : accepted.get("required").items()) {
            String field = name.text();
            if (field.isEmpty() || supplied.contains(field) || ignored(receiver, accepted.get("properties").get(field))) {
                continue;
            }
            String part = label + "." + field;
            if (request) {
                differences.add(after, Kind.FIELD, name, "Старый клиент может не передать поле " + part);
            } else {
                differences.add(after, Kind.LOST, updated, "Старый клиент рассчитывает получить поле " + part);
            }
        }
    }

    private boolean ignored(ApiDocument api, YamlNode node) {
        return api.resolve(node).get(request ? "readOnly" : "writeOnly").is("true");
    }
}
