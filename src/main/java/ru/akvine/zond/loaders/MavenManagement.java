package ru.akvine.zond.loaders;

import ru.akvine.zond.loaders.MavenClasspathResolver.Dependency;
import ru.akvine.zond.loaders.MavenClasspathResolver.Model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** Явные ограничения цепочки POM имеют приоритет над импортами. Внутри BOM действует собственная область свойств. */
public record MavenManagement(Map<String, String> versions, Map<String, Dependency> restrictions) {
    public static MavenManagement build(List<Dependency> declarations, Function<Dependency, Optional<Model>> load) {
        Map<String, String> versions = new LinkedHashMap<>();
        Map<String, Dependency> restrictions = new LinkedHashMap<>();
        for (Dependency declaration : declarations) {
            if (!isImport(declaration)) {
                String key = declaration.key();
                versions.put(key, declaration.version());
                if (!declaration.scope().isEmpty() || !declaration.exclusions().isEmpty()) {
                    restrictions.put(key, declaration);
                }
            }
        }
        for (Dependency declaration : declarations) {
            if (isImport(declaration)) {
                load.apply(declaration).ifPresent(bom -> {
                    bom.management().restrictions().forEach((key, value) -> {
                        if (!versions.containsKey(key)) {
                            restrictions.put(key, value);
                        }
                    });
                    bom.managed().forEach(versions::putIfAbsent);
                });
            }
        }
        return new MavenManagement(Map.copyOf(versions), Map.copyOf(restrictions));
    }

    public static boolean isImport(Dependency declaration) {
        return "pom".equals(declaration.type()) && "import".equals(declaration.scope());
    }

    public Dependency apply(Dependency dependency) {
        String key = dependency.key();
        String version = dependency.version().isEmpty() ? versions.getOrDefault(key, "") : dependency.version();
        Dependency defaults = restrictions.get(key);
        String scope = dependency.scope();
        Set<String> exclusions = dependency.exclusions();
        if (defaults != null) {
            if (scope.isEmpty()) {
                scope = defaults.scope();
            }
            if (exclusions.isEmpty()) {
                exclusions = defaults.exclusions();
            }
        }
        if (dependency.version().equals(version) && dependency.scope().equals(scope)
                && dependency.exclusions().equals(exclusions)) {
            return dependency;
        }
        return new Dependency(dependency.group(), dependency.artifact(), version, scope, dependency.type(),
                dependency.optional(), exclusions, dependency.classifier(), dependency.artifactOnly());
    }
}
