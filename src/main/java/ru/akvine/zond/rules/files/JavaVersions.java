package ru.akvine.zond.rules.files;

import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

/** Целевая версия классов для каждой сборки в снимке проекта. Внешние файлы и скрипты не исполняются. */
public final class JavaVersions {
    private static final Set<String> GRADLE_BUILDS = Set.of("build.gradle", "build.gradle.kts");

    private final Path root;
    private final Map<Path, JavaCompilation> builds;
    private final Map<Path, JavaCompilation> directories;

    public JavaVersions(List<TextFile> files) {
        this(Path.of("."), files, new MavenPoms(files));
    }

    private JavaVersions(Path base, List<TextFile> files, MavenPoms poms) {
        root = base.toAbsolutePath().normalize();
        Map<Path, JavaCompilation> byFile = new HashMap<>();
        Map<Path, JavaCompilation> byDirectory = new HashMap<>();
        for (TextFile file : files) {
            JavaCompilation compilation;
            if (TextFiles.isPom(file)) {
                compilation = MavenCompilation.read(file, poms);
            } else if (TextFiles.isGradle(file) && GRADLE_BUILDS.contains(file.name())) {
                compilation = GradleCompilation.read(file.lines());
            } else {
                continue;
            }
            Path path = location(file.path());
            byFile.put(path, compilation);
            byDirectory.merge(path.getParent(), compilation, JavaVersions::consistent);
        }
        builds = Map.copyOf(byFile);
        directories = Map.copyOf(byDirectory);
    }

    public static JavaVersions of(ScanContext context) {
        return context.indexes().module(JavaVersions.class,
                () -> new JavaVersions(context.root(), context.textFiles(), MavenPoms.of(context)));
    }

    public static OptionalInt lowest(List<TextFile> files) {
        return new JavaVersions(files).builds.values().stream()
                .mapToInt(JavaCompilation::runtime).filter(target -> target > 0).min();
    }

    public JavaCompilation build(TextFile file) {
        return builds.getOrDefault(location(file.path()), JavaCompilation.UNKNOWN);
    }

    /** Самостоятельная дочерняя сборка останавливает поиск, даже если версия вычисляется во время сборки. */
    public JavaCompilation forSource(Path path) {
        return nearest(path, JavaCompilation.UNKNOWN);
    }

    public OptionalInt deployment(Path path) {
        JavaCompilation fallback = directories.size() == 1
                ? directories.values().iterator().next() : JavaCompilation.UNKNOWN;
        int target = nearest(path, fallback).runtime();
        return target == 0 ? OptionalInt.empty() : OptionalInt.of(target);
    }

    public Map<Path, Integer> explicitTargets() {
        Map<Path, Integer> result = new HashMap<>();
        directories.forEach((root, version) -> result.put(root, version.explicitTarget()));
        return result;
    }

    private JavaCompilation nearest(Path path, JavaCompilation fallback) {
        for (Path dir = location(path).getParent(); dir != null; dir = dir.getParent()) {
            JavaCompilation local = directories.get(dir);
            if (local != null) {
                return local;
            }
        }
        return fallback;
    }

    private Path location(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        if (path.isAbsolute() || absolute.startsWith(root)) {
            return absolute;
        }
        return root.resolve(path).normalize();
    }

    private static JavaCompilation consistent(JavaCompilation first, JavaCompilation next) {
        if (first.runtime() != next.runtime()) {
            return JavaCompilation.UNKNOWN;
        }
        return first.explicitTarget() == 0 ? first : next;
    }
}
