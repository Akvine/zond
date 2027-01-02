package ru.akvine.zond.models;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Результат разрешения зависимостей одного запуска. Корни модулей — абсолютные пути. */
public record ModuleClasspath(Map<Path, Scope> modules, List<String> missingModels) {
    public static final ModuleClasspath EMPTY = new ModuleClasspath(Map.of());
    public static final Scope UNASSIGNED = new Scope(List.of(), List.of(), Set.of());

    public ModuleClasspath(Map<Path, Scope> modules) {
        this(modules, List.of());
    }

    public ModuleClasspath {
        modules = Map.copyOf(modules);
        missingModels = List.copyOf(missingModels);
    }

    /** Порядок библиотек и модулей соответствует порядку поиска классов. */
    public record Scope(List<Path> jars, List<Path> sources, Set<Path> estimated, boolean exported, Set<String> missing) {
        public Scope(List<Path> jars, List<Path> sources, Set<Path> estimated, boolean exported) {
            this(jars, sources, estimated, exported, Set.of());
        }

        public Scope(List<Path> jars, List<Path> sources, Set<Path> estimated) {
            this(jars, sources, estimated, false);
        }

        public Scope {
            jars = List.copyOf(jars);
            sources = List.copyOf(sources);
            estimated = Set.copyOf(estimated);
            missing = Set.copyOf(missing);
        }
    }

    public Scope forFile(Path source) {
        return moduleOf(source).map(modules::get).orElse(UNASSIGNED);
    }

    /** Для тестовых исходников выбираем их собственный набор зависимостей. */
    public Optional<Path> moduleOf(Path source) {
        Path directory = source.toAbsolutePath().normalize().getParent();
        while (directory != null) {
            if (modules.containsKey(directory)) {
                return Optional.of(directory);
            }
            directory = directory.getParent();
        }
        return Optional.empty();
    }
}
