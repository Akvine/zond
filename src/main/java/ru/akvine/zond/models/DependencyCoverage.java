package ru.akvine.zond.models;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/** Для анализа вызова нужны его участники. Для поиска использований нужны также возможные вызывающие модули. */
public final class DependencyCoverage {
    public static final DependencyCoverage EMPTY = new DependencyCoverage(ModuleClasspath.EMPTY);
    private final ModuleClasspath classpath;
    private final Set<String> assigned = new HashSet<>();
    private final Set<Path> incomplete = new HashSet<>();
    private final Set<Path> visibleToIncomplete = new HashSet<>();

    public DependencyCoverage(ModuleClasspath classpath) {
        this.classpath = classpath;
        classpath.modules().forEach((root, scope) -> {
            if (!scope.missing().isEmpty()) {
                assigned.addAll(scope.missing());
                incomplete.add(root);
                visibleToIncomplete.add(root);
                visibleToIncomplete.addAll(scope.sources());
            }
        });
    }

    public boolean covers(Set<String> missing) {
        return assigned.containsAll(missing);
    }

    public boolean affects(Path file) {
        return classpath.moduleOf(file).map(incomplete::contains).orElse(true);
    }

    public boolean affectsUsages(Path file) {
        return classpath.moduleOf(file).map(visibleToIncomplete::contains).orElse(true);
    }
}
