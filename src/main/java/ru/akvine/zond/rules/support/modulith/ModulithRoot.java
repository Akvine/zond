package ru.akvine.zond.rules.support.modulith;

import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.Review;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Выбираем проект с подтверждённым Spring Modulith. Обычная структура Spring Boot не задаёт закрытых модулей. */
public record ModulithRoot(SourceFile entry, Set<String> packages, Set<String> shared, boolean qualified,
                           boolean explicit, List<SourceFile> files) {
    public static List<ModulithRoot> discover(Review review) {
        List<SourceFile> production = new ArrayList<>();
        List<SourceFile> entries = new ArrayList<>();
        Set<SourceFile> marked = new HashSet<>();
        for (SourceFile file : review.context().sources()) {
            if (ExecutionSources.test(file)) {
                continue;
            }
            production.add(file);
            if (entry(file).isPresent()) {
                entries.add(file);
            }
            if (ModulithMetadata.declaration(file, "ApplicationModule").isPresent()
                    || ModulithMetadata.declaration(file, "NamedInterface").isPresent()) {
                marked.add(file);
            }
        }
        if (entries.isEmpty() || marked.isEmpty() && entries.stream().noneMatch(ModulithRoot::explicitRoot)) {
            return List.of();
        }
        String strategy = review.setting("spring.modulith.detection-strategy").orElse("direct-sub-packages");
        if (!strategy.equals("direct-sub-packages") && !strategy.equals("explicitly-annotated")) {
            return List.of();
        }
        List<ModulithRoot> result = new ArrayList<>();
        Modules modules = Modules.of(review.context().sources());
        for (SourceFile entry : entries) {
            String name = ModulithMetadata.namespace(entry);
            if (name.isEmpty()) {
                continue;
            }
            AnnotationExpr annotation = entry(entry).orElseThrow();
            Set<String> packages = new LinkedHashSet<>();
            packages.add(name);
            packages.addAll(ModulithMetadata.values(annotation, review.classes(), "additionalPackages").orElse(Set.of()));
            List<SourceFile> selected = production.stream()
                    .filter(file -> matches(packages, ModulithMetadata.namespace(file)))
                    .filter(file -> !modules.areSeparate(entry.path(), file.path()))
                    .toList();
            if (selected.isEmpty() || !explicitRoot(entry) && selected.stream().noneMatch(marked::contains)) {
                continue;
            }
            Optional<Set<String>> shared = ModulithMetadata.values(annotation, review.classes(), "sharedModules");
            if (shared.isPresent()) {
                result.add(new ModulithRoot(entry, Set.copyOf(packages), shared.get(),
                        ModulithMetadata.enabled(annotation, "useFullyQualifiedModuleNames", false),
                        strategy.equals("explicitly-annotated"), selected));
            }
        }
        return result;
    }

    private static boolean matches(Set<String> packages, String name) {
        for (String root : packages) {
            if (name.startsWith(root + ".")) {
                return true;
            }
        }
        return false;
    }

    private static Optional<AnnotationExpr> entry(SourceFile file) {
        return file.unit().getTypes().stream().flatMap(type -> type.getAnnotations().stream())
                .filter(annotation -> ModulithMetadata.matches(annotation, "Modulithic")
                        || ModulithMetadata.matches(annotation, "Modulith")
                        || ModulithMetadata.matches(annotation, "SpringBootApplication"))
                .min(Comparator.comparing(annotation -> ModulithMetadata.matches(annotation, "SpringBootApplication")));
    }

    private static boolean explicitRoot(SourceFile file) {
        return entry(file).filter(annotation -> !ModulithMetadata.matches(annotation, "SpringBootApplication")).isPresent();
    }

    public String base(String pack) {
        String longest = "";
        for (String root : packages) {
            if (pack.startsWith(root + ".") && root.length() > longest.length()) {
                longest = root;
            }
        }
        return longest;
    }
}
