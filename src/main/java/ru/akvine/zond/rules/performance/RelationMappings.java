package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.Type;
import org.springframework.util.StringUtils;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.beans.Introspector;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Стратегия выборки определяется у самой коллекции либо у типа, прокси которого загружает Hibernate. */
public final class RelationMappings {
    private static final Set<String> ENTITIES = Set.of("Entity", "MappedSuperclass");
    private static final Set<String> COLLECTIONS = Set.of("OneToMany", "ManyToMany", "ElementCollection");
    private static final Set<String> REFERENCES = Set.of("ManyToOne", "OneToOne");

    private RelationMappings() {
    }

    public static boolean entity(ClassOrInterfaceDeclaration type) {
        return Annotations.find(type, ENTITIES).filter(RelationMappings::jpa).isPresent()
                && !Annotations.has(type, "JmixEntity");
    }

    public static Map<String, Map<String, String>> lazy(ProjectClasses classes, boolean globalBatch) {
        Map<String, Map<String, String>> result = new HashMap<>();
        for (ClassOrInterfaceDeclaration entity : classes.all()) {
            if (!entity(entity)) {
                continue;
            }
            Map<String, String> fields = new HashMap<>();
            ClassOrInterfaceDeclaration current = entity;
            for (int step = 0; current != null && step < 12; step++) {
                for (FieldDeclaration field : current.getFields()) {
                    if (!field.isStatic() && lazy(field, field.getVariable(0).getType(), classes, globalBatch)) {
                        String name = field.getVariable(0).getNameAsString();
                        fields.putIfAbsent("get" + StringUtils.capitalize(name), name);
                    }
                }
                for (MethodDeclaration method : current.getMethods()) {
                    String name = method.getNameAsString();
                    if (!method.isStatic() && name.startsWith("get") && name.length() > 3 && method.getParameters().isEmpty()
                            && lazy(method, method.getType(), classes, globalBatch)) {
                        fields.putIfAbsent(name, Introspector.decapitalize(name.substring(3)));
                    }
                }
                current = classes.parent(current).filter(parent -> Annotations.hasAny(parent, ENTITIES)).orElse(null);
            }
            if (!fields.isEmpty()) {
                result.put(entity.getNameAsString(), fields);
            }
        }
        return result;
    }

    public static boolean lazy(NodeWithAnnotations<?> member, Type type, ProjectClasses classes, boolean globalBatch) {
        if (member.getAnnotations().isEmpty() || Annotations.has(member, "Transient")) {
            return false;
        }
        boolean collection = Annotations.find(member, COLLECTIONS).filter(RelationMappings::jpa)
                .filter(annotation -> !fetch(annotation, "EAGER")).isPresent();
        boolean reference = Annotations.find(member, REFERENCES).filter(RelationMappings::jpa)
                .filter(annotation -> fetch(annotation, "LAZY")).isPresent();
        if (!collection && !reference) {
            return false;
        }
        Optional<Boolean> batch = batch(member);
        if (reference && batch.isEmpty() && type.isClassOrInterfaceType()) {
            batch = classes.resolve(type.asClassOrInterfaceType()).flatMap(RelationMappings::batch);
        }
        if (batch.orElse(globalBatch)) {
            return false;
        }
        String strategy = Annotations.find(member, "Fetch")
                .filter(annotation -> AnnotationOrigin.matches(annotation, "org.hibernate.annotations"))
                .map(annotation -> Evidence.member(annotation, "value")).orElse("");
        return !Set.of("JOIN", "SUBSELECT").contains(strategy.substring(strategy.lastIndexOf('.') + 1));
    }

    public static boolean fetch(AnnotationExpr annotation, String mode) {
        String fetch = Evidence.member(annotation, "fetch");
        return fetch.substring(fetch.lastIndexOf('.') + 1).equals(mode);
    }

    public static Optional<Boolean> batch(NodeWithAnnotations<?> declaration) {
        return Annotations.find(declaration, "BatchSize")
                .filter(annotation -> AnnotationOrigin.matches(annotation, "org.hibernate.annotations"))
                .map(annotation -> Evidence.positive(Evidence.member(annotation, "size")) > 1);
    }

    public static boolean jpa(AnnotationExpr annotation) {
        return AnnotationOrigin.matches(annotation, "jakarta.persistence") || AnnotationOrigin.matches(annotation, "javax.persistence");
    }
}
