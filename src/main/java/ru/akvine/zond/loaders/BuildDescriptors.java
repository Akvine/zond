package ru.akvine.zond.loaders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Единый снимок файлов сборки в рамках одного разрешения зависимостей. */
public record BuildDescriptors(Path directory, List<Path> poms, List<Path> gradle) {
    private static final Set<String> IGNORED = Set.of("build", "target", "out", "node_modules", ".git", ".gradle", ".idea");
    private static final Set<String> SCRIPTS = Set.of("build.gradle", "build.gradle.kts");
    private static final String POM = "pom.xml";

    public BuildDescriptors {
        poms = List.copyOf(poms);
        gradle = List.copyOf(gradle);
    }

    public static BuildDescriptors find(Path root) {
        Path location = root.toAbsolutePath().normalize();
        Path directory = Files.isDirectory(location) ? location : location.getParent();
        if (directory == null || !Files.isDirectory(directory)) {
            return new BuildDescriptors(location, List.of(), List.of());
        }
        List<Path> poms = new ArrayList<>();
        List<Path> scripts = new ArrayList<>();
        for (Path file : ResourceFiles.list(directory, IGNORED, BuildDescriptors::descriptor)) {
            if (POM.equals(file.getFileName().toString())) {
                poms.add(file);
            } else if (!buildLogic(directory.relativize(file))) {
                scripts.add(file);
            }
        }
        return new BuildDescriptors(directory, poms, scripts);
    }

    public static boolean descriptor(Path file) {
        String name = file.getFileName().toString();
        return POM.equals(name) || SCRIPTS.contains(name) || GradleLayout.SETTINGS.contains(name);
    }

    /** buildSrc относится к сборке Gradle. Для Maven каталог с таким именем остаётся обычным модулем. */
    public static boolean buildLogic(Path relative) {
        for (Path part : relative) {
            if (part.toString().equals("buildSrc")) {
                return true;
            }
        }
        return false;
    }
}
