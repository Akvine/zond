package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.openapi.ApiDocument.Parameter;
import ru.akvine.zond.rules.support.openapi.ApiDocument.PathItem;
import ru.akvine.zond.rules.support.openapi.OpenApiChecks.Kind;
import ru.akvine.zond.rules.support.openapi.OpenApiParameters.Parameters;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Совпадение формы двух путей проверяем независимо от HTTP-методов и имён переменных. */
public final class OpenApiPaths {
    private static final Pattern VARIABLE = Pattern.compile("\\{([^/{}]+)}");
    private static final int MAX_EXPANDED_PARAMETERS = 250_000;
    private final Map<String, String> shapes = new HashMap<>();
    private final Map<String, String> operations = new HashMap<>();
    private final ApiDocument api;
    private final OpenApiChecks issues;
    private final OpenApiParameters parameters;
    private long expanded;

    public OpenApiPaths(ApiDocument api, OpenApiChecks issues, OpenApiParameters parameters) {
        this.api = api;
        this.issues = issues;
        this.parameters = parameters;
    }

    public void inspect() {
        for (PathItem path : api.paths()) {
            String address = path.path();
            String shape = VARIABLE.matcher(address).replaceAll("_");
            if (!address.startsWith("/") || shape.contains("{") || shape.contains("}")) {
                issues.add(api, Kind.PATH, path.declaration(), "Недопустимый путь '" + address
                        + "'. Путь начинается с /, каждая переменная заключена в парные фигурные скобки");
                continue;
            }
            String previous = shapes.putIfAbsent(canonical(address), address);
            if (previous != null) {
                issues.add(api, Kind.SHAPE, path.declaration(), "Адреса '" + address + "' и '" + previous
                        + "' эквивалентны. Объедините операции в одном описании пути");
            }
            Set<String> names = names(address);
            YamlNode arguments = path.value().get("parameters");
            expanded += arguments.items().size();
            if (expanded > MAX_EXPANDED_PARAMETERS) {
                continue;
            }
            Parameters inherited = parameters.read(arguments);
            for (Map.Entry<String, YamlNode> entry : path.operations().entrySet()) {
                YamlNode operation = entry.getValue();
                String key = entry.getKey() + " " + address;
                operation(operation, key);
                expanded += inherited.values().size() + names.size() + operation.get("parameters").items().size();
                if (expanded <= MAX_EXPANDED_PARAMETERS) {
                    Parameters all = inherited.overlay(parameters.read(operation.get("parameters")));
                    validate(key, operation, names, all);
                }
            }
        }
        if (!api.firstEdition()) {
            webhooks();
        }
    }

    public static String canonical(String path) {
        return VARIABLE.matcher(path).replaceAll("{}");
    }

    private Set<String> names(String path) {
        Set<String> names = new LinkedHashSet<>();
        Matcher matcher = VARIABLE.matcher(path);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }

    private void operation(YamlNode node, String key) {
        YamlNode id = node.get("operationId");
        if (id.isScalar()) {
            String first = operations.putIfAbsent(id.text(), key);
            if (first != null) {
                issues.add(api, Kind.OPERATION, id, "Идентификатор '" + id.text() + "' используется для "
                        + first + " и " + key + ". Идентификаторы должны быть уникальны в пределах контракта");
            }
        }
        issues.responses(api, node, key);
    }

    private void webhooks() {
        for (Map.Entry<String, YamlNode> entry : api.root().get("webhooks").entries().entrySet()) {
            YamlNode item = api.resolve(entry.getValue());
            expanded += 1L + item.get("additionalOperations").entries().size();
            if (expanded > MAX_EXPANDED_PARAMETERS) {
                return;
            }
            ApiDocument.operations(item, api.version()).forEach((verb, node) ->
                    operation(node, "webhook " + entry.getKey() + " " + verb));
        }
    }

    private void validate(String key, YamlNode operation, Set<String> names, Parameters all) {
        if (api.extended()) {
            parameters.queryString(all, operation, key);
        }
        Set<String> absent = new LinkedHashSet<>(names);
        List<Parameter> extra = new ArrayList<>();
        for (Parameter parameter : all.values().keySet()) {
            if (parameter.location().equals("path") && !absent.remove(parameter.name())) {
                extra.add(parameter);
            }
        }
        if (all.complete() && !absent.isEmpty()) {
            String hint = extra.isEmpty() ? "" : ". Проверьте имена объявленных параметров "
                    + extra.stream().map(Parameter::name).toList();
            issues.add(api, Kind.MISSING, operation, "Для " + key + " не заданы параметры пути " + absent + hint);
            return;
        }
        for (Parameter parameter : extra) {
            issues.add(api, Kind.EXTRA, all.values().get(parameter),
                    "Параметр '" + parameter.name() + "' не встречается в адресе " + key);
        }
    }
}
