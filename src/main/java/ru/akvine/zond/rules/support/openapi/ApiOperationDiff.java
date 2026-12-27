package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.openapi.ApiDocument.Parameter;
import ru.akvine.zond.rules.support.openapi.ApiDocument.PathItem;
import ru.akvine.zond.rules.support.openapi.OpenApiCompatibility.Kind;
import ru.akvine.zond.rules.support.openapi.OpenApiParameters.Parameters;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Разделяет изменение HTTP-контракта и изменение вложенных данных. */
public final class ApiOperationDiff {
    private static final long MAX_ENTRIES = 200_000;
    private static final Set<String> STRUCTURED = Set.of("array", "object");
    private final ApiDocument before;
    private final ApiDocument after;
    private final OpenApiCompatibility differences;
    private final ApiSchemaDiff inputs;
    private final ApiSchemaDiff outputs;
    private long entries;

    public ApiOperationDiff(ApiDocument before, ApiDocument after, OpenApiCompatibility differences) {
        this.before = before;
        this.after = after;
        this.differences = differences;
        inputs = new ApiSchemaDiff(before, after, differences, true);
        outputs = new ApiSchemaDiff(before, after, differences, false);
    }

    public void compare(PathItem previous, PathItem next, String verb) {
        YamlNode original = previous.operations().get(verb);
        YamlNode updated = next.operations().get(verb);
        String label = verb + " " + next.path();
        entries += previous.value().get("parameters").items().size() + next.value().get("parameters").items().size()
                + original.get("parameters").items().size() + updated.get("parameters").items().size()
                + original.get("responses").entries().size();
        if (entries > MAX_ENTRIES) {
            return;
        }
        Parameters first = OpenApiParameters.overlay(before, previous.value(), original);
        Parameters second = OpenApiParameters.overlay(after, next.value(), updated);
        if (first.complete() && second.complete()) {
            parameters(first, second, label);
        }
        request(original, updated, label);
        responses(original, updated, label);
    }

    private void parameters(Parameters first, Parameters second, String label) {
        for (Map.Entry<Parameter, YamlNode> entry : second.values().entrySet()) {
            Parameter key = entry.getKey();
            YamlNode oldValue = first.values().getOrDefault(key, YamlNode.missing());
            YamlNode newValue = entry.getValue();
            String description = label + " " + key.location() + " '" + key.name() + "'";
            if (!key.location().equals("path") && newlyRequired(oldValue, newValue)) {
                differences.add(after, Kind.INPUT, newValue, description + " теперь обязателен");
                continue;
            }
            if (!oldValue.exists()) {
                continue;
            }
            YamlNode former = oldValue.get("schema");
            YamlNode current = newValue.get("schema");
            if (serialization(key, oldValue, newValue)) {
                differences.add(after, Kind.STYLE, newValue,
                        description + " использует другую комбинацию style и explode");
            }
            inputs.compare(former, current, description);
            media(oldValue, newValue, description, true);
        }
    }

    private boolean serialization(Parameter parameter, YamlNode original, YamlNode current) {
        String oldType = before.resolve(original.get("schema")).get("type").text();
        String newType = after.resolve(current.get("schema")).get("type").text();
        if (!STRUCTURED.contains(oldType) || !oldType.equals(newType)) {
            return false;
        }
        String defaultStyle = switch (parameter.location()) {
            case "query", "cookie" -> "form";
            default -> "simple";
        };
        String from = style(original, defaultStyle);
        String to = style(current, defaultStyle);
        return !from.equals(to) || explode(original, from) != explode(current, to);
    }

    private String style(YamlNode node, String fallback) {
        return node.get("style").exists() ? node.get("style").text() : fallback;
    }

    private boolean explode(YamlNode node, String style) {
        return node.get("explode").exists() ? node.get("explode").is("true") : style.equals("form");
    }

    private boolean newlyRequired(YamlNode original, YamlNode updated) {
        return updated.get("required").is("true") && !original.get("required").is("true");
    }

    private void request(YamlNode original, YamlNode updated, String label) {
        YamlNode prior = before.resolve(original.get("requestBody"));
        YamlNode body = after.resolve(updated.get("requestBody"));
        if (original.get("requestBody").exists() && !prior.exists()
                || updated.get("requestBody").exists() && !body.exists()) {
            return;
        }
        if (newlyRequired(prior, body)) {
            differences.add(after, Kind.INPUT, body, label + " теперь требует тело запроса");
        }
        if (prior.exists() && !body.exists()) {
            differences.add(after, Kind.MEDIA, updated, label + " больше не описывает приём тела запроса");
        } else if (prior.exists()) {
            media(prior, body, label + " запрос", true);
        }
    }

    private void responses(YamlNode original, YamlNode updated, String label) {
        YamlNode current = updated.get("responses");
        if (!current.exists()) {
            return;
        }
        for (Map.Entry<String, YamlNode> response : original.get("responses").entries().entrySet()) {
            String status = response.getKey();
            if (status.length() != 3 || status.charAt(0) != '2') {
                continue;
            }
            YamlNode matching = current.get(status);
            if (!matching.exists()) {
                matching = current.get("2XX").exists() ? current.get("2XX") : current.get("default");
            }
            if (!matching.exists()) {
                differences.add(after, Kind.SUCCESS, current, label + " больше не объявляет ответ " + status);
                continue;
            }
            YamlNode oldBody = before.resolve(response.getValue());
            YamlNode body = after.resolve(matching);
            if (oldBody.exists() && body.exists()) {
                media(oldBody, body, label + " ответ " + status, false);
            }
        }
    }

    private void media(YamlNode original, YamlNode updated, String label, boolean request) {
        Map<String, YamlNode> content = updated.get("content").entries();
        for (Map.Entry<String, YamlNode> entry : original.get("content").entries().entrySet()) {
            entries += content.size() + 1L;
            if (entries > MAX_ENTRIES) {
                return;
            }
            String mime = entry.getKey();
            YamlNode accepted = find(content, mime);
            if (!accepted.exists()) {
                differences.add(after, request ? Kind.MEDIA : Kind.SUCCESS, updated,
                        label + " больше не описывает тип " + mime);
                continue;
            }
            ApiSchemaDiff schema = request ? inputs : outputs;
            schema.compare(entry.getValue().get("schema"), accepted.get("schema"), label + " " + mime);
        }
    }

    private YamlNode find(Map<String, YamlNode> content, String type) {
        if (content.containsKey(type)) {
            return content.get(type);
        }
        String mime = canonical(type);
        String prefix = mime.substring(0, mime.indexOf('/') + 1);
        YamlNode fallback = YamlNode.missing();
        for (Map.Entry<String, YamlNode> candidate : content.entrySet()) {
            String key = canonical(candidate.getKey());
            if (key.equals(mime)) {
                return candidate.getValue();
            }
            if (key.equals(prefix + "*") || key.equals("*/*") && !fallback.exists()) {
                fallback = candidate.getValue();
            }
        }
        return fallback;
    }

    private String canonical(String type) {
        int position = type.indexOf(';');
        return (position < 0 ? type : type.substring(0, position)).trim().toLowerCase(Locale.ROOT);
    }
}
