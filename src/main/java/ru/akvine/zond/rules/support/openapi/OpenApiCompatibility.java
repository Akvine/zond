package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.openapi.ApiDocument.PathItem;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Сопоставление по документу, шаблону пути и методу. Ветку сравниваем с общей точкой ветвления. */
public final class OpenApiCompatibility {
    public enum Kind {
        OPERATION, INPUT, REQUEST, FIELD, LOST, RESPONSE, SUCCESS, MEDIA, STYLE
    }

    public record Problem(Kind kind, Path file, int line, String message) {
    }

    private final Set<Problem> problems = new LinkedHashSet<>();

    private OpenApiCompatibility(ScanContext context) {
        OpenApiBaseline baseline = OpenApiBaseline.of(context);
        for (ApiDocument updated : OpenApiDocuments.files(context)) {
            if (updated.duplicates().isEmpty()) {
                baseline.before(updated.file().path()).ifPresent(before -> compare(before, updated));
            }
        }
    }

    public static void inspect(Review scan, Kind kind) {
        OpenApiCompatibility result = scan.context().indexes().module(OpenApiCompatibility.class,
                () -> new OpenApiCompatibility(scan.context()));
        for (Problem problem : result.problems) {
            if (problem.kind() == kind) {
                scan.report(problem.file(), problem.line(), problem.message());
            }
        }
    }

    public void add(ApiDocument api, Kind kind, YamlNode site, String message) {
        problems.add(new Problem(kind, api.file().path(), site.line(), message));
    }

    private void compare(ApiDocument before, ApiDocument after) {
        if (!after.root().get("paths").exists() || !before.root().get("paths").exists()) {
            return;
        }
        Map<String, PathItem> current = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        for (PathItem path : after.paths()) {
            String key = OpenApiPaths.canonical(path.path());
            if (current.put(key, path) != null) {
                ambiguous.add(key);
            }
        }
        ApiOperationDiff comparator = new ApiOperationDiff(before, after, this);
        for (PathItem original : before.paths()) {
            String key = OpenApiPaths.canonical(original.path());
            PathItem updated = current.get(key);
            if (ambiguous.contains(key) || updated != null && !updated.value().exists()) {
                continue;
            }
            for (Map.Entry<String, YamlNode> entry : original.operations().entrySet()) {
                String verb = entry.getKey();
                String address = verb + " " + original.path();
                if (updated == null || !updated.operations().containsKey(verb)) {
                    YamlNode site = updated == null ? after.root().get("paths") : updated.declaration();
                    add(after, Kind.OPERATION, site, "Отсутствует " + address
                            + ". Проверьте переход клиентов на другой адрес или HTTP-метод");
                } else {
                    comparator.compare(original, updated, verb);
                }
            }
        }
    }
}
