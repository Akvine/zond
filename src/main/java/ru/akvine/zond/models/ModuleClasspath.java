package ru.akvine.zond.models;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Результат разрешения зависимостей одного запуска. Корни модулей — абсолютные пути. */
public record ModuleClasspath(Map<Path, Scope> modules) {
    public static final ModuleClasspath EMPTY = new ModuleClasspath(Map.of());
    public static final Scope UNASSIGNED = new Scope(List.of(), List.of(), Set.of());

    public ModuleClasspath {
        modules = Map.copyOf(modules);
    }

    /** Порядок библиотек и модулей соответствует порядку поиска классов. */
    public record Scope(List<Path> jars, List<Path> sources, Set<Path> estimated) {
        public Scope {
            jars = List.copyOf(jars);
            sources = List.copyOf(sources);
            estimated = Set.copyOf(estimated);
        }
    }

    public Scope forFile(Path source) {
        Path directory = source.toAbsolutePath().normalize().getParent();
        while (directory != null) {
            Scope scope = modules.get(directory);
            if (scope != null) {
                return scope;
            }
            directory = directory.getParent();
        }
        return UNASSIGNED;
    }
}
