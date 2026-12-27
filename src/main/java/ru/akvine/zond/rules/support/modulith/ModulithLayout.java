package ru.akvine.zond.rules.support.modulith;

import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** Граница — базовый пакет, а не физический Maven-модуль. Идентификатор может отличаться от имени пакета. */
public final class ModulithLayout {
    public record Boundary(String pack, String id, String parent, boolean open, Optional<Set<String>> allowed,
                           Optional<AnnotationExpr> annotation) {
        public boolean childOf(Boundary other) {
            return pack.startsWith(other.pack + ".");
        }
    }

    private final Map<String, Boundary> byPackage = new LinkedHashMap<>();
    private final Map<String, Boundary> byId = new LinkedHashMap<>();
    private final Map<String, Set<String>> namedPackages = new HashMap<>();
    private boolean ambiguous;

    public ModulithLayout(ModulithRoot root, ProjectClasses classes) {
        Set<String> bases = new TreeSet<>();
        Map<String, AnnotationExpr> declarations = new HashMap<>();
        for (SourceFile file : root.files()) {
            String name = ModulithMetadata.namespace(file);
            if (!root.explicit()) {
                int next = name.indexOf('.', root.base(name).length() + 1);
                bases.add(next < 0 ? name : name.substring(0, next));
            }
            ModulithMetadata.declaration(file, "ApplicationModule").ifPresent(annotation -> {
                bases.add(name);
                if (declarations.put(name, annotation) != null) {
                    ambiguous = true;
                }
            });
            ModulithMetadata.declaration(file, "NamedInterface").ifPresent(annotation ->
                    namedPackages.put(name, ModulithMetadata.interfaces(annotation, name, classes)));
        }
        for (String base : bases) {
            Optional<AnnotationExpr> annotation = Optional.ofNullable(declarations.get(base));
            String id = annotation.flatMap(marker -> ModulithMetadata.values(marker, classes, "id"))
                    .stream().flatMap(Set::stream).filter(value -> !value.isBlank()).findFirst()
                    .orElseGet(() -> root.qualified() ? base : base.substring(root.base(base).length() + 1));
            String parent = owner(base).map(Boundary::pack).orElse("");
            Optional<Set<String>> allowed = annotation
                    .filter(marker -> ModulithMetadata.present(marker, "allowedDependencies"))
                    .flatMap(marker -> ModulithMetadata.values(marker, classes, "allowedDependencies"));
            Boundary boundary = new Boundary(base, id, parent,
                    annotation.filter(ModulithMetadata::open).isPresent(), allowed, annotation);
            byPackage.put(base, boundary);
            if (byId.put(id, boundary) != null) {
                ambiguous = true;
            }
        }
    }

    public boolean usable() {
        return !ambiguous && !byPackage.isEmpty();
    }

    public Collection<Boundary> modules() {
        return byPackage.values();
    }

    public Boundary module(String id) {
        return byId.get(id);
    }

    public Set<String> exposed(String pack) {
        return namedPackages.getOrDefault(pack, Set.of());
    }

    public Optional<Boundary> owner(String packageName) {
        String current = packageName;
        while (!current.isEmpty()) {
            Boundary boundary = byPackage.get(current);
            if (boundary != null) {
                return Optional.of(boundary);
            }
            int dot = current.lastIndexOf('.');
            current = dot == -1 ? "" : current.substring(0, dot);
        }
        return Optional.empty();
    }
}
