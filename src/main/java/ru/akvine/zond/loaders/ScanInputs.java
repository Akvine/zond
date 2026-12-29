package ru.akvine.zond.loaders;

import ru.akvine.zond.enums.TextFileType;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/** Общий отбор входных файлов для сравнения по хешам и чтения снимка Git. */
public final class ScanInputs {
    private static final Set<String> CONTEXT_NAMES = Set.of(".gitignore", ".dockerignore", "settings.gradle",
            "settings.gradle.kts", "gradle.lockfile", "libs.versions.toml", "spring.factories", "spring.handlers", "spring.schemas");

    private ScanInputs() {
    }

    public static boolean supported(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".java") || name.endsWith(".properties") || name.endsWith(".yaml")
                || name.endsWith(".yml") || TextFileType.isCandidate(file) || SensitiveResources.supports(file);
    }

    public static boolean forSnapshot(Path relative) {
        String name = relative.getFileName().toString();
        return supported(relative) || CONTEXT_NAMES.contains(name) || relative.endsWith(Path.of(".mvn", "maven.config"))
                || name.endsWith(".gradle") && relative.getParent() != null
                        && name.equals(relative.getParent().getFileName() + ".gradle")
                || relative.toString().replace('\\', '/').contains("META-INF/services/");
    }
}
