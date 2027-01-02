package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.rules.support.hibernate.HibernateMappings;

import java.util.Set;

/** Связь может быть объявлена на свойстве или унаследована от базовой модели. */
public enum PersistenceMembers {
    LAZY, IDENTIFIER, ATTRIBUTE, UNKNOWN;

    private static final Set<String> TO_MANY = Set.of("OneToMany", "ManyToMany", "ElementCollection");
    private static final Set<String> TO_ONE = Set.of("OneToOne", "ManyToOne");

    public static PersistenceMembers find(ProjectClasses classes, String type, String property, String getter) {
        ClassOrInterfaceDeclaration owner = classes.find(type).orElse(null);
        for (int i = 0; owner != null && i < 12; i++) {
            for (MethodDeclaration method : owner.getMethodsByName(getter)) {
                if (method.getParameters().isEmpty() && !method.isStatic()) {
                    PersistenceMembers slot = mapping(method);
                    if (slot != UNKNOWN) {
                        return slot;
                    }
                }
            }
            FieldDeclaration field = owner.getFieldByName(property).orElse(null);
            if (field != null && !field.isStatic()) {
                PersistenceMembers slot = mapping(field);
                if (slot != UNKNOWN) {
                    return slot;
                }
            }
            owner = classes.parent(owner).orElse(null);
        }
        return UNKNOWN;
    }

    public static PersistenceMembers mapping(NodeWithAnnotations<?> member) {
        if (member.getAnnotations().isEmpty()) {
            return UNKNOWN;
        }
        if (HibernateMappings.jpa(member, "Transient").isPresent()) {
            return ATTRIBUTE;
        }
        if (HibernateMappings.jpa(member, "Id").isPresent() || HibernateMappings.jpa(member, "EmbeddedId").isPresent()) {
            return IDENTIFIER;
        }
        boolean joined = HibernateMappings.hibernate(member, "Fetch")
                .map(fetch -> Evidence.member(fetch, "value"))
                .filter(name -> name.equals("JOIN") || name.endsWith(".JOIN")).isPresent();
        for (AnnotationExpr annotation : member.getAnnotations()) {
            String name = annotation.getName().getIdentifier();
            if (!(TO_MANY.contains(name) || TO_ONE.contains(name)) || HibernateMappings.jpa(member, name).isEmpty()) {
                continue;
            }
            String fetch = Evidence.member(annotation, "fetch");
            String strategy = fetch.substring(fetch.lastIndexOf('.') + 1);
            boolean lazy = TO_MANY.contains(name) ? !strategy.equals("EAGER") : strategy.equals("LAZY");
            return lazy && !joined ? LAZY : ATTRIBUTE;
        }
        return UNKNOWN;
    }
}
