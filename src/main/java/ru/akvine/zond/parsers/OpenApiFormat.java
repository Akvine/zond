package ru.akvine.zond.parsers;

import ru.akvine.zond.enums.TextFileType;

import java.util.List;
import java.util.regex.Pattern;

/** Версия документа OpenAPI задаётся верхнеуровневым полем openapi, независимо от имени файла. */
public final class OpenApiFormat {
    private static final Pattern VERSION = Pattern.compile("3\\.[012]\\.[0-9]+(?:[-+][\\w.+-]+)?");
    private static final Pattern YAML = Pattern.compile(
            "^\uFEFF?(?:openapi|\"openapi\"|'openapi')\\s*:\\s*['\"]?(3\\.[012]\\.[0-9]+(?:[-+][\\w.+-]+)?)['\"]?\\s*(?:#.*)?$");

    private OpenApiFormat() {
    }

    public static boolean supported(String version) {
        return VERSION.matcher(version).matches();
    }

    public static boolean yaml(List<String> lines) {
        int indentation = -1;
        for (String line : lines) {
            String content = line.stripLeading();
            if (content.isEmpty() || content.startsWith("#") || content.startsWith("%") || content.equals("---")) {
                continue;
            }
            int offset = line.length() - content.length();
            if (indentation < 0) {
                if (content.startsWith("{")) {
                    return JsonHeader.of(lines).filter(TextFileType.OPENAPI::equals).isPresent()
                            || YamlParser.parse(lines).filter(items -> items.size() == 1)
                            .map(items -> supported(items.getFirst().get("openapi").text())).orElse(false);
                }
                indentation = offset;
            }
            if (offset == indentation && content.contains("openapi") && YAML.matcher(content).matches()) {
                return true;
            }
        }
        return false;
    }
}
