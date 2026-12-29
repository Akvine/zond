package ru.akvine.zond.loaders;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/** Дополнительные текстовые ресурсы. Явно исключаем известные сгенерированные файлы и отчёты. */
public final class SensitiveResources {
    private static final Set<String> EXTENSIONS = Set.of(
            "json", "jsonl", "ndjson", "xml", "yaml", "yml", "properties", "env", "ini", "cfg", "conf",
            "toml", "http", "rest", "csv", "tsv", "tfvars", "tf", "sh", "ps1", "bat", "cmd", "kts", "gradle",
            "md", "mdx", "rst", "adoc", "txt");
    private static final Set<String> IGNORED = Set.of(
            "package-lock.json", "npm-shrinkwrap.json", "composer.lock", "gradlew.bat", "gradle-wrapper.properties",
            "settings.gradle", "settings.gradle.kts", "libs.versions.toml");
    private static final Set<String> NAMES = Set.of(".npmrc", ".pypirc", ".netrc", ".env");

    private SensitiveResources() {
    }

    public static boolean supports(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (IGNORED.contains(name)) {
            return false;
        }
        if (NAMES.contains(name) || name.startsWith(".env.") || name.equals("credentials")
                || name.equals("credentials.local") || name.endsWith(".env.local")) {
            return true;
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0 || !EXTENSIONS.contains(name.substring(dot + 1))) {
            return false;
        }
        // Группу настроек Spring включает отдельный флаг. Отключение группы не должно менять маршрут файла.
        boolean spring = name.startsWith("application") || name.startsWith("bootstrap")
                || name.startsWith("microprofile-config");
        return !spring || !(name.endsWith(".yml") || name.endsWith(".yaml") || name.endsWith(".properties"));
    }
}
