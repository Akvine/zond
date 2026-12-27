package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.models.DuplicateKey;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.Review;

import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Общая проверка структуры. Одно нарушение сохраняется один раз, даже если на компонент ссылаются много операций. */
public final class OpenApiChecks {
    public enum Kind {
        PATH, SHAPE, OPERATION, PARAMETER, MISSING, EXTRA, REQUIRED, REFERENCE, CONTENT, STATUS, RESPONSES,
        DESCRIPTION, EXAMPLES, DUPLICATE, LOCATION, ROOT
    }

    public record Problem(Kind kind, Path file, int line, String message) {
    }

    private final Set<Problem> problems = new LinkedHashSet<>();
    private final Set<YamlNode> inspected = Collections.newSetFromMap(new IdentityHashMap<>());

    private OpenApiChecks(ScanContext context) {
        OpenApiDocuments.files(context).forEach(this::inspect);
    }

    public static void inspect(Review scan, Kind kind) {
        OpenApiChecks checks = scan.context().indexes().module(OpenApiChecks.class,
                () -> new OpenApiChecks(scan.context()));
        for (Problem problem : checks.problems) {
            if (problem.kind() == kind) {
                scan.report(problem.file(), problem.line(), problem.message());
            }
        }
    }

    public void add(ApiDocument api, Kind kind, YamlNode node, String message) {
        problems.add(new Problem(kind, api.file().path(), node.line(), message));
    }

    private void inspect(ApiDocument api) {
        inspected.clear();
        if (!api.duplicates().isEmpty()) {
            for (DuplicateKey key : api.duplicates()) {
                problems.add(new Problem(Kind.DUPLICATE, api.file().path(), key.line(),
                        "Первое определение находится на строке " + key.firstLine()
                                + ". Разные потребители могут получить разные значения"));
            }
            return;
        }
        root(api);
        OpenApiParameters parameters = new OpenApiParameters(api, this);
        OpenApiPaths paths = new OpenApiPaths(api, this, parameters);
        paths.inspect();
        api.root().get("components").get("parameters").entries().values().forEach(parameters::declaration);
        api.root().get("components").get("responses").entries().values().forEach(item -> response(api, item));
        api.root().get("components").get("requestBodies").entries().values()
                .forEach(body -> media(api, body.get("content")));
        references(api, api.root(), false, false);
        inspected.clear();
    }

    private void root(ApiDocument api) {
        YamlNode root = api.root();
        YamlNode info = root.get("info");
        if (!info.get("title").exists() || !info.get("version").exists()) {
            add(api, Kind.ROOT, info.exists() ? info : root, "Задайте поля info.title и info.version");
        }
        if (!root.get("paths").exists() && (api.firstEdition()
                || !root.get("webhooks").exists() && !root.get("components").exists())) {
            add(api, Kind.ROOT, root, api.firstEdition() ? "Для OpenAPI 3.0 обязателен раздел paths"
                    : "Нужен хотя бы один из разделов paths, webhooks или components");
        }
    }

    /** Не интерпретируем данные примеров и значения схем как указания прочитать компонент. */
    private void references(ApiDocument api, YamlNode node, boolean namedMap, boolean scoped) {
        boolean nestedScope = scoped || !api.firstEdition() && !namedMap && node.get("$id").exists();
        if (!namedMap && !nestedScope && api.pointers().missing(node.get("$ref").text())) {
            add(api, Kind.REFERENCE, node.get("$ref"), "Не удалось разрешить локальный JSON Pointer в $ref."
                    + " Проверьте раздел, точное имя и экранирование ~0 и ~1");
        }
        for (Map.Entry<String, YamlNode> entry : node.entries().entrySet()) {
            String name = entry.getKey();
            if (!namedMap && (name.startsWith("x-") || DATA.contains(name))) {
                continue;
            }
            boolean children = !namedMap && (MAPS.contains(name) || name.equals("parameters") && entry.getValue().isMap());
            references(api, entry.getValue(), children, nestedScope);
        }
        for (YamlNode item : node.items()) {
            references(api, item, false, nestedScope);
        }
    }

    private static final Set<String> DATA = Set.of("example", "value", "default", "enum", "const", "externalValue");
    private static final Set<String> MAPS = Set.of("paths", "webhooks", "schemas", "examples", "properties", "$defs",
            "patternProperties", "dependentSchemas", "headers", "requestBodies", "callbacks", "links",
            "responses", "content", "pathItems", "securitySchemes", "additionalOperations");

    public void responses(ApiDocument api, YamlNode operation, String identity) {
        if (!inspected.add(operation)) {
            return;
        }
        YamlNode body = api.resolve(operation.get("requestBody"));
        media(api, body.get("content"));
        YamlNode responses = operation.get("responses");
        if (!responses.exists() && !api.firstEdition()) {
            return;
        }
        boolean found = false;
        for (Map.Entry<String, YamlNode> entry : responses.entries().entrySet()) {
            String code = entry.getKey();
            if (code.startsWith("x-")) {
                continue;
            }
            found = true;
            if (!code.equals("default") && !STATUS.matcher(code).matches()) {
                add(api, Kind.STATUS, entry.getValue(), identity + " содержит ключ '" + code
                        + "'. Укажите код 100–599, диапазон вроде 2XX или default");
                continue;
            }
            response(api, entry.getValue());
        }
        if (!found) {
            add(api, Kind.RESPONSES, responses.exists() ? responses : operation,
                    "Задайте хотя бы один вариант ответа для " + identity);
        }
    }

    private static final Pattern STATUS = Pattern.compile("[1-5](?:[0-9]{2}|XX)");

    private void response(ApiDocument api, YamlNode declaration) {
        if (declaration.get("$ref").exists()) {
            return;
        }
        if (!api.extended() && !declaration.get("description").exists()) {
            add(api, Kind.DESCRIPTION, declaration, "Добавьте description к ответу OpenAPI " + api.version());
        }
        media(api, declaration.get("content"));
    }

    private void media(ApiDocument api, YamlNode content) {
        if (content.exists() && inspected.add(content)) {
            content.entries().values().forEach(node -> examples(api, node));
        }
    }

    public void examples(ApiDocument api, YamlNode node) {
        if (node.get("example").exists() && node.get("examples").exists()) {
            add(api, Kind.EXAMPLES, node.get("examples"),
                    "Оставьте отдельный пример example или набор именованных примеров examples");
        }
    }
}
