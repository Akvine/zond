package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule.Relation;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.JpaProperties;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.beans.Introspector;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Путь к сущности относительно корня выборки. Обращения с одинаковыми именами на разных уровнях различаются. */
public final class RelationPaths {
    private static final Set<String> COLLECTIONS = Set.of("OneToMany", "ManyToMany");
    private final Map<String, Optional<String>> targets = new HashMap<>();
    private final ProjectClasses classes;

    public RelationPaths(ProjectClasses classes) {
        this.classes = classes;
    }

    public static String property(String getter) {
        return getter.startsWith("get") && getter.length() > 3 ? Introspector.decapitalize(getter.substring(3)) : null;
    }

    public String target(String owner, String field) {
        if (owner == null || field == null) {
            return null;
        }
        return targets.computeIfAbsent(owner + "." + field, ignored -> classes.find(owner)
                .flatMap(type -> JpaProperties.typeOf(type, List.of(field), classes))
                .filter(RelationMappings::entity)
                .map(ClassOrInterfaceDeclaration::getNameAsString)).orElse(null);
    }

    public boolean inverse(Relation relation, String path) {
        int dot = path.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        String incoming = path.substring(path.lastIndexOf('.', dot - 1) + 1, dot);
        ClassOrInterfaceDeclaration type = classes.find(relation.entity()).orElse(null);
        for (int step = 0; type != null && step < 12; step++, type = classes.parent(type).orElse(null)) {
            for (FieldDeclaration field : type.getFields()) {
                if (field.getVariable(0).getNameAsString().equals(relation.field()) && mappedBy(field, incoming)) {
                    return true;
                }
            }
            for (MethodDeclaration method : type.getMethods()) {
                if (relation.field().equals(property(method.getNameAsString())) && mappedBy(method, incoming)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean mappedBy(NodeWithAnnotations<?> member, String incoming) {
        return Annotations.find(member, COLLECTIONS).filter(RelationMappings::jpa)
                .filter(annotation -> incoming.equals(Evidence.member(annotation, "mappedBy"))).isPresent();
    }
}
