package ru.akvine.zond.rules.support.openapi;

import ru.akvine.zond.models.DuplicateKey;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.parsers.JsonDocument;
import ru.akvine.zond.parsers.JsonHeader;
import ru.akvine.zond.parsers.OpenApiFormat;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.parsers.YamlParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Разобранный контракт. Пути сохраняют регистр, статус и media type хранятся строками. */
public record ApiDocument(TextFile file, YamlNode root, List<DuplicateKey> duplicates, ApiPointers pointers,
                          String version, List<PathItem> paths) {
    private static final Set<String> VERBS = Set.of("get", "post", "put", "head", "delete", "patch", "options", "trace");
    private static final int MAX_OPERATIONS = 50_000;

    public record PathItem(String path, YamlNode declaration, YamlNode value, Map<String, YamlNode> operations) {
    }

    public record Parameter(String location, String name) {
        public static Parameter of(YamlNode node) {
            String location = node.get("in").text();
            String name = node.get("name").text();
            return new Parameter(location, location.equals("header") ? name.toLowerCase(Locale.ROOT) : name);
        }
    }

    public static Optional<ApiDocument> parse(TextFile file) {
        List<DuplicateKey> duplicates = new ArrayList<>();
        Optional<YamlNode> parsed = JsonHeader.matches(file.path())
                ? JsonDocument.parse(file.lines(), duplicates)
                : YamlParser.parse(file.lines(), duplicates).filter(items -> items.size() == 1).map(List::getFirst);
        if (parsed.isEmpty()) {
            return Optional.empty();
        }
        YamlNode root = parsed.get();
        String version = root.get("openapi").text();
        if (!OpenApiFormat.supported(version)) {
            return Optional.empty();
        }
        ApiPointers pointers = new ApiPointers(root);
        List<PathItem> paths = new ArrayList<>();
        int count = 0;
        for (Map.Entry<String, YamlNode> entry : root.get("paths").entries().entrySet()) {
            String path = entry.getKey();
            if (path.startsWith("x-")) {
                continue;
            }
            YamlNode item = pointers.resolve(entry.getValue());
            Map<String, YamlNode> operations = operations(item, version);
            count += operations.size();
            if (count > MAX_OPERATIONS) {
                return Optional.empty();
            }
            paths.add(new PathItem(path, entry.getValue(), item, operations));
        }
        return Optional.of(new ApiDocument(file, root, List.copyOf(duplicates), pointers, version, List.copyOf(paths)));
    }

    public static Map<String, YamlNode> operations(YamlNode path, String version) {
        Map<String, YamlNode> result = new LinkedHashMap<>();
        boolean extended = version.startsWith("3.2.");
        path.entries().forEach((key, value) -> {
            if (VERBS.contains(key) || extended && key.equals("query")) {
                result.put(key.toUpperCase(Locale.ROOT), value);
            }
        });
        if (extended) {
            path.get("additionalOperations").entries().forEach(result::putIfAbsent);
        }
        return Collections.unmodifiableMap(result);
    }

    public YamlNode resolve(YamlNode node) {
        return pointers.resolve(node);
    }

    public boolean firstEdition() {
        return version.startsWith("3.0.");
    }

    public boolean extended() {
        return version.startsWith("3.2.");
    }
}
