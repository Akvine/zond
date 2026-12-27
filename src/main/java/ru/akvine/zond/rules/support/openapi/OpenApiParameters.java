package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.openapi.ApiDocument.Parameter;
import ru.akvine.zond.rules.support.openapi.OpenApiChecks.Kind;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Разделяем повтор в одном списке и разрешённое переопределение на уровне операции. */
public final class OpenApiParameters {
    private static final Set<String> LOCATIONS = Set.of("path", "query", "header", "cookie");

    public record Parameters(Map<Parameter, YamlNode> values, boolean complete) {
        public Parameters overlay(Parameters local) {
            if (local.values.isEmpty() && local.complete) {
                return this;
            }
            Map<Parameter, YamlNode> combined = new LinkedHashMap<>(values);
            combined.putAll(local.values);
            return new Parameters(Collections.unmodifiableMap(combined), complete && local.complete);
        }
    }

    private final Set<YamlNode> checked = Collections.newSetFromMap(new IdentityHashMap<>());
    private final ApiDocument api;
    private final OpenApiChecks issues;

    public OpenApiParameters(ApiDocument api, OpenApiChecks checks) {
        this.api = api;
        this.issues = checks;
    }

    public static Parameters overlay(ApiDocument api, YamlNode path, YamlNode operation) {
        OpenApiParameters parameters = new OpenApiParameters(api, null);
        return parameters.read(path.get("parameters")).overlay(parameters.read(operation.get("parameters")));
    }

    public Parameters read(YamlNode list) {
        Map<Parameter, YamlNode> values = new LinkedHashMap<>();
        boolean complete = true;
        for (YamlNode argument : list.items()) {
            YamlNode node = api.resolve(argument);
            if (!node.exists()) {
                complete = false;
                continue;
            }
            if (issues != null) {
                declaration(node);
            }
            Parameter key = Parameter.of(node);
            if (!validLocation(key) || !node.get("name").exists()) {
                complete = false;
                continue;
            }
            if (values.put(key, node) != null && issues != null) {
                issues.add(api, Kind.PARAMETER, argument, "Повтор параметра " + key.location() + " '" + key.name()
                        + "'. Разместите общее определение на уровне пути и при необходимости переопределите в операции");
            }
        }
        return new Parameters(Collections.unmodifiableMap(values), complete);
    }

    public void queryString(Parameters declarations, YamlNode operation, String key) {
        int whole = 0;
        boolean parts = false;
        for (Parameter parameter : declarations.values().keySet()) {
            if (parameter.location().equals("querystring")) {
                whole++;
            } else if (parameter.location().equals("query")) {
                parts = true;
            }
        }
        if (whole > 1 || whole > 0 && parts) {
            issues.add(api, Kind.CONTENT, operation,
                    key + " может описать строку запроса одним querystring или отдельными параметрами query");
        }
    }

    private boolean validLocation(Parameter key) {
        return LOCATIONS.contains(key.location()) || api.extended() && key.location().equals("querystring");
    }

    public void declaration(YamlNode node) {
        if (!checked.add(node) || node.get("$ref").exists()) {
            return;
        }
        Parameter parameter = Parameter.of(node);
        if (!validLocation(parameter) || !node.get("name").exists()) {
            issues.add(api, Kind.LOCATION, node, "Укажите name и допустимый in для OpenAPI " + api.version());
            return;
        }
        if (parameter.location().equals("path") && !node.get("required").is("true")) {
            issues.add(api, Kind.REQUIRED, node, "Установите required: true для параметра пути '"
                    + parameter.name() + "'");
        }
        YamlNode content = node.get("content");
        boolean schema = node.get("schema").exists();
        if (schema == content.exists() || content.exists() && content.entries().size() != 1
                || parameter.location().equals("querystring") && (schema || node.get("style").exists()
                || node.get("explode").exists() || node.get("allowReserved").exists())) {
            issues.add(api, Kind.CONTENT, node, "Параметр '" + parameter.name()
                    + "' должен содержать один из вариантов описания. Используйте schema или content с одним"
                    + " типом данных. Для querystring допустим только content");
        }
        issues.examples(api, node);
        content.entries().values().forEach(media -> issues.examples(api, media));
    }
}
