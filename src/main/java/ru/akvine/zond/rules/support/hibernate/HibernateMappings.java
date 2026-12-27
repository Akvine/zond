package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.JpaEntities;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Review;

/** Разрешает объявления аннотаций и константы в пределах одного проекта. */
public final class HibernateMappings {
    private static final PerSources<HibernateMappings> CACHE = new PerSources<>();
    private static final String HIBERNATE = "org.hibernate.annotations";

    private final ProjectClasses classes;
    private final List<ClassOrInterfaceDeclaration> entities;
    private final Map<String, List<ClassOrInterfaceDeclaration>> entityNames = new HashMap<>();

    private final Map<String, List<ClassOrInterfaceDeclaration>> tables = new HashMap<>();

    private HibernateMappings(List<SourceFile> sources) {
        classes = ProjectClasses.of(sources);
        entities = classes.all().stream().filter(type -> !type.isInterface() && jpa(type, "Entity").isPresent()).toList();
        for (ClassOrInterfaceDeclaration type : entities) {
            EntityMapping.tableName(type, classes).map(HibernateMappings::normalize)
                    .ifPresent(table -> tables.computeIfAbsent(table, key -> new ArrayList<>()).add(type));
            AnnotationExpr entity = jpa(type, "Entity").orElseThrow();
            String name = stringOr(entity, "name", type.getNameAsString());
            if (!name.isBlank()) {
                entityNames.computeIfAbsent(name, key -> new ArrayList<>()).add(type);
            }
        }
    }

    public static HibernateMappings of(Review scan) {
        return CACHE.get(scan.context().sources(), HibernateMappings::new);
    }

    public List<ClassOrInterfaceDeclaration> entities() {
        return entities;
    }

    public ProjectClasses classes() {
        return classes;
    }

    public Optional<ClassOrInterfaceDeclaration> byEntityName(String name) {
        List<ClassOrInterfaceDeclaration> choices = entityNames.getOrDefault(name, List.of());
        return choices.size() == 1 ? Optional.of(choices.getFirst()) : Optional.empty();
    }

    public Optional<ClassOrInterfaceDeclaration> byTable(String name) {
        List<ClassOrInterfaceDeclaration> choices = tables.getOrDefault(normalize(name), List.of());
        return choices.size() == 1 ? Optional.of(choices.getFirst()) : Optional.empty();
    }

    public static Optional<AnnotationExpr> hibernate(NodeWithAnnotations<?> target, String name) {
        return Annotations.find(target, name).filter(HibernateMappings::hibernate);
    }

    public static boolean hibernate(AnnotationExpr annotation) {
        return AnnotationOrigin.matches(annotation, HIBERNATE);
    }

    public static Optional<AnnotationExpr> jpa(NodeWithAnnotations<?> target, String name) {
        return Annotations.find(target, name).filter(JpaEntities::persistenceAnnotation);
    }

    public Optional<String> text(Expression expression) {
        Optional<String> text = AnnotationValues.text(expression, classes);
        if (text.isPresent()) {
            return text;
        }
        return ConstantValues.evaluate(Nodes.unwrap(expression)).filter(String.class::isInstance).map(String.class::cast);
    }

    public Optional<String> member(AnnotationExpr annotation, String key) {
        List<Expression> values = AnnotationValues.expressions(annotation, Set.of(key));
        return values.size() == 1 ? text(values.getFirst()) : Optional.empty();
    }

    public String stringOr(AnnotationExpr annotation, String key, String fallback) {
        if (Queries.member(annotation, key).isEmpty()) {
            return fallback;
        }
        return member(annotation, key).map(value -> value.isBlank() ? fallback : value).orElse("");
    }

    public static boolean flag(AnnotationExpr annotation, String name, boolean expected) {
        return Queries.member(annotation, name).flatMap(ConstantValues::evaluate)
                .filter(Boolean.valueOf(expected)::equals).isPresent();
    }

    public static String normalize(String name) {
        if (name.length() > 1 && ((name.startsWith("\"") && name.endsWith("\""))
                || (name.startsWith("`") && name.endsWith("`")) || (name.startsWith("[") && name.endsWith("]")))) {
            name = name.substring(1, name.length() - 1);
        }
        return name.toLowerCase(Locale.ROOT);
    }
}
