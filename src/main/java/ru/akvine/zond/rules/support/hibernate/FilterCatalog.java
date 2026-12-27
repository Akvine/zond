package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Review;

/** Имена фильтров задаются на уровне SessionFactory, также встречаются в package-info.java. */
public final class FilterCatalog {
    private static final PerSources<FilterCatalog> CACHE = new PerSources<>();
    private final Map<String, List<Definition>> definitions = new HashMap<>();
    private final HibernateMappings mappings;

    public record Definition(AnnotationExpr node, String name, boolean auto, boolean byKey,
                             String condition, Map<String, String> parameters, Set<String> resolved) {
    }

    public record Use(AnnotationExpr node, Definition definition, String condition) {
        public Set<String> usedParameters() {
            return HibernateSql.parse(condition).namedParameters();
        }
    }

    private FilterCatalog(List<SourceFile> files, HibernateMappings mappings) {
        this.mappings = mappings;
        for (SourceFile file : files) {
            for (AnnotationExpr annotation : file.nodesOf(AnnotationExpr.class)) {
                if (!annotation.getName().getIdentifier().equals("FilterDef") || !HibernateMappings.hibernate(annotation)) {
                    continue;
                }
                Definition definition = definition(annotation);
                if (definition != null) {
                    definitions.computeIfAbsent(definition.name(), key -> new ArrayList<>()).add(definition);
                }
            }
        }
    }

    public static FilterCatalog of(Review scan) {
        return CACHE.get(scan.context().sources(), files -> new FilterCatalog(files, HibernateMappings.of(scan)));
    }

    public boolean isEmpty() {
        return definitions.isEmpty();
    }

    private Definition definition(AnnotationExpr annotation) {
        String name = mappings.member(annotation, "name").orElse("");
        if (name.isBlank()) {
            return null;
        }
        Map<String, String> parameters = new LinkedHashMap<>();
        Set<String> resolved = new LinkedHashSet<>();
        for (Expression item : AnnotationValues.expressions(annotation, Set.of("parameters"))) {
            if (!(item instanceof AnnotationExpr param)) {
                return null;
            }
            String key = mappings.member(param, "name").orElse("");
            if (key.isBlank()) {
                return null;
            }
            Expression type = Queries.member(param, "type").orElse(null);
            parameters.put(key, type instanceof ClassExpr literal ? LocalTypes.typeName(literal.getType()) : "");
            if (Queries.member(param, "resolver").isPresent()) {
                resolved.add(key);
            }
        }
        return new Definition(annotation, name, HibernateMappings.flag(annotation, "autoEnabled", true),
                HibernateMappings.flag(annotation, "applyToLoadByKey", true),
                mappings.member(annotation, "defaultCondition").orElse(""), Map.copyOf(parameters), Set.copyOf(resolved));
    }

    public Definition named(String name, Node site) {
        List<Definition> matches = definitions.getOrDefault(name, List.of());
        if (matches.size() == 1) {
            return matches.getFirst();
        }
        // У нескольких persistence units могут совпадать имена. Не переносим настройку из чужого класса.
        ClassOrInterfaceDeclaration local = site.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (local == null) {
            return null;
        }
        Definition own = null;
        for (Definition candidate : matches) {
            if (candidate.node().findAncestor(ClassOrInterfaceDeclaration.class).orElse(null) == local) {
                if (own != null) {
                    return null;
                }
                own = candidate;
            }
        }
        return own;
    }

    public void each(ClassOrInterfaceDeclaration entity, Consumer<Use> consumer) {
        for (AnnotationExpr annotation : entity.getAnnotations()) {
            if (annotation.getName().getIdentifier().equals("Filters") && HibernateMappings.hibernate(annotation)) {
                for (Expression nested : AnnotationValues.expressions(annotation, Set.of("value"))) {
                    if (nested instanceof AnnotationExpr filter) {
                        visit(filter, consumer);
                    }
                }
            } else {
                visit(annotation, consumer);
            }
        }
    }

    private void visit(AnnotationExpr annotation, Consumer<Use> consumer) {
        if (!annotation.getName().getIdentifier().equals("Filter") || !HibernateMappings.hibernate(annotation)) {
            return;
        }
        Definition definition = named(mappings.member(annotation, "name").orElse(""), annotation);
        if (definition == null) {
            return;
        }
        String condition = mappings.stringOr(annotation, "condition", definition.condition());
        if (!condition.isBlank()) {
            consumer.accept(new Use(annotation, definition, condition));
        }
    }
}
