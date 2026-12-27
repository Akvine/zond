package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.parsers.YamlNode;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Разворачивает простые пересечения схем и явный вариант null, сохраняя исходные строки полей. */
public final class ApiSchemaProjection {
    private static final Set<String> METADATA = Set.of("title", "description", "summary", "example", "examples",
            "default", "deprecated", "$comment", "externalDocs", "xml");
    private static final int MAX_DEPTH = 32;
    private static final int MAX_NODES = 16_384;
    private static final int MAX_COMBINED = 200_000;
    private final Map<YamlNode, YamlNode> projected = new IdentityHashMap<>();
    private final ApiDocument api;
    private int remaining = MAX_COMBINED;

    public ApiSchemaProjection(ApiDocument api) {
        this.api = api;
    }

    public YamlNode project(YamlNode node) {
        return project(node, 0);
    }

    private YamlNode project(YamlNode node, int depth) {
        if (!node.exists() || depth >= MAX_DEPTH || remaining < 0) {
            return YamlNode.missing();
        }
        YamlNode previous = projected.get(node);
        if (previous != null) {
            return previous;
        }
        if (projected.size() >= MAX_NODES) {
            return YamlNode.missing();
        }
        // Пока узел раскрывается, повторная ссылка на него означает цикл, а не новый вариант схемы.
        projected.put(node, YamlNode.missing());
        YamlNode result = resolve(node, depth);
        projected.put(node, result);
        return result;
    }

    private YamlNode resolve(YamlNode node, int depth) {
        if (node.isScalar()) {
            return node.is("true") && !api.firstEdition() ? YamlNode.map(node.line(), Map.of()) : YamlNode.missing();
        }
        boolean reference = node.get("$ref").exists();
        if (reference && (api.firstEdition() || node.entries().size() == 1)) {
            return project(api.pointers().follow(node), depth + 1);
        }
        if (!api.firstEdition() && node.get("nullable").exists()) {
            Map<String, YamlNode> members = new LinkedHashMap<>(node.entries());
            members.remove("nullable");
            node = YamlNode.map(node.line(), members);
        }
        if (node.get("anyOf").exists() || node.get("oneOf").exists()) {
            return nullableUnion(node, depth);
        }
        if (reference || node.get("allOf").exists()) {
            return intersection(node, depth);
        }
        return node;
    }

    private YamlNode nullableUnion(YamlNode node, int depth) {
        String key = node.get("oneOf").exists() ? "oneOf" : "anyOf";
        List<YamlNode> choices = node.get(key).items();
        if (choices.size() != 2 || node.entries().keySet().stream().anyMatch(k -> !key.equals(k) && !METADATA.contains(k))) {
            return YamlNode.missing();
        }
        YamlNode first = project(choices.getFirst(), depth + 1);
        YamlNode second = project(choices.getLast(), depth + 1);
        YamlNode base = nullOnly(first) ? second : nullOnly(second) ? first : YamlNode.missing();
        YamlNode type = base.get("type");
        if (!type.isScalar() || type.is("null") || base.get("nullable").is("true") || !ApiSchemaBounds.simple(base)) {
            return YamlNode.missing();
        }
        Map<String, YamlNode> fields = new LinkedHashMap<>(base.entries());
        YamlNode nullable = YamlNode.scalar(node.line(), "null");
        fields.put("type", YamlNode.list(type.line(), List.of(type, nullable)));
        if (base.get("enum").exists() || base.get("const").exists()) {
            if (base.get("enum").exists() && base.get("const").exists()) {
                return YamlNode.missing();
            }
            List<YamlNode> members = new ArrayList<>(base.get("enum").items());
            if (base.get("const").exists()) {
                members.add(fields.remove("const"));
            }
            members.add(YamlNode.scalar(node.line(), "null", YamlNode.ScalarType.NULL));
            fields.put("enum", YamlNode.list(node.line(), members));
        }
        return YamlNode.map(node.line(), fields);
    }

    private boolean nullOnly(YamlNode branch) {
        return branch.get("type").is("null")
                && branch.entries().keySet().stream().allMatch(k -> k.equals("type") || METADATA.contains(k));
    }

    private YamlNode intersection(YamlNode node, int depth) {
        List<YamlNode> parts = new ArrayList<>();
        if (node.get("$ref").exists()) {
            parts.add(project(api.pointers().follow(node), depth + 1));
        }
        for (YamlNode part : node.get("allOf").items()) {
            if (--remaining < 0 || parts.size() >= MAX_NODES) {
                return YamlNode.missing();
            }
            parts.add(project(part, depth + 1));
        }
        if (parts.isEmpty()) {
            return YamlNode.missing();
        }
        parts.add(node);
        Map<String, YamlNode> result = new LinkedHashMap<>();
        Map<String, YamlNode> fields = new LinkedHashMap<>();
        Map<String, YamlNode> names = new LinkedHashMap<>();
        int nonEmpty = 0;
        for (YamlNode part : parts) {
            if (!part.exists()) {
                return YamlNode.missing();
            }
            remaining -= part.entries().size() + part.get("properties").entries().size() + part.get("required").items().size();
            if (remaining < 0) {
                return YamlNode.missing();
            }
            boolean constraints = false;
            for (Map.Entry<String, YamlNode> entry : part.entries().entrySet()) {
                String key = entry.getKey();
                if (METADATA.contains(key) || key.equals("$ref") || key.equals("allOf")) {
                    continue;
                }
                constraints = true;
                YamlNode value = entry.getValue();
                if (key.equals("properties")) {
                    for (Map.Entry<String, YamlNode> property : value.entries().entrySet()) {
                        if (fields.put(property.getKey(), property.getValue()) != null) {
                            return YamlNode.missing();
                        }
                    }
                } else if (key.equals("required")) {
                    value.items().forEach(name -> names.putIfAbsent(name.text(), name));
                } else {
                    YamlNode prior = result.putIfAbsent(key, value);
                    if (prior != null && (!prior.isScalar() || !prior.text().equals(value.text())
                            || prior.scalarType() != value.scalarType())) {
                        return YamlNode.missing();
                    }
                }
            }
            if (constraints) {
                nonEmpty++;
            }
        }
        // additionalProperties относится к своей ветви allOf и не видит объявлений соседней схемы.
        if (nonEmpty > 1 && result.containsKey("additionalProperties") && !result.get("additionalProperties").is("true")) {
            return YamlNode.missing();
        }
        if (!fields.isEmpty()) {
            result.put("properties", YamlNode.map(node.line(), fields));
        }
        if (!names.isEmpty()) {
            result.put("required", YamlNode.list(node.line(), List.copyOf(names.values())));
        }
        return YamlNode.map(node.line(), result);
    }
}
