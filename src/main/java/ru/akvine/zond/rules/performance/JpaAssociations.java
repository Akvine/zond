package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.JpaProperties;
import ru.akvine.zond.rules.support.JpqlPaths;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.RepositoryEntities;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Отображение ассоциаций с учётом имени сущности, наследования и доступа через геттер. */
public final class JpaAssociations {
    private static final Set<String> COLLECTION = Set.of("OneToMany", "ManyToMany", "ElementCollection");
    private static final Set<String> REFERENCE = Set.of("OneToOne", "ManyToOne");
    private static final Pattern PATH = Pattern.compile("\\.");
    private static final Pattern ATTRIBUTE = Pattern.compile("\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*");
    private final ProjectClasses classes;
    private JpqlPaths names;

    public enum Kind {
        COLLECTION, REFERENCE, OTHER, UNKNOWN
    }

    public record Fetch(String path, boolean certain) {
    }

    public JpaAssociations(ProjectClasses classes) {
        this.classes = classes;
    }

    public JpqlPaths names() {
        if (names == null) {
            names = new JpqlPaths(classes);
        }
        return names;
    }

    public ClassOrInterfaceDeclaration entity(String entityName, ClassOrInterfaceDeclaration repository) {
        ClassOrInterfaceDeclaration entity = repository == null ? null
                : RepositoryEntities.entityOf(repository, classes).orElse(null);
        if (entityName.isEmpty() || entityName.equals("#{#entityName}")) {
            return entity;
        }
        if (entity != null && entity.getNameAsString().equals(entityName)) {
            return entity;
        }
        return names().entity(entityName).or(() -> classes.find(entityName)).orElse(null);
    }

    public Kind kind(ClassOrInterfaceDeclaration owner, String property) {
        if (owner == null || property.isBlank()) {
            return Kind.UNKNOWN;
        }
        MethodDeclaration getter = JpaProperties.getter(owner, property, classes).orElse(null);
        if (getter != null && kind(getter) != Kind.UNKNOWN) {
            return kind(getter);
        }
        ClassOrInterfaceDeclaration current = owner;
        for (int step = 0; current != null && step < 16; step++) {
            FieldDeclaration field = current.getFieldByName(property).orElse(null);
            if (field != null) {
                Kind mapping = kind(field);
                return mapping == Kind.UNKNOWN ? Kind.OTHER : mapping;
            }
            current = classes.parent(current).orElse(null);
        }
        return getter == null ? Kind.UNKNOWN : Kind.OTHER;
    }

    public static Kind kind(NodeWithAnnotations<?> member) {
        if (Annotations.has(member, "Transient")) {
            return Kind.OTHER;
        }
        if (Annotations.find(member, COLLECTION).filter(RelationMappings::jpa).isPresent()) {
            return Kind.COLLECTION;
        }
        if (Annotations.find(member, REFERENCE).filter(RelationMappings::jpa).isPresent()) {
            return Kind.REFERENCE;
        }
        return Kind.UNKNOWN;
    }

    public ClassOrInterfaceDeclaration target(ClassOrInterfaceDeclaration owner, String name) {
        return owner == null ? null : JpaProperties.typeOf(owner, List.of(name), classes).orElse(null);
    }

    public static boolean validPath(String path) {
        if (path == null || path.isEmpty() || path.length() > 512) {
            return false;
        }
        for (String name : PATH.split(path, 17)) {
            if (!ATTRIBUTE.matcher(name).matches()) {
                return false;
            }
        }
        return true;
    }

    public Fetch collection(ClassOrInterfaceDeclaration root, Set<String> loaded) {
        Fetch possible = null;
        for (String path : loaded.stream().sorted().toList()) {
            ClassOrInterfaceDeclaration owner = root;
            if (!validPath(path)) {
                continue;
            }
            for (String attribute : PATH.split(path, 17)) {
                Kind kind = kind(owner, attribute);
                if (kind == Kind.COLLECTION) {
                    return new Fetch(path, true);
                }
                if (kind == Kind.UNKNOWN && owner == null && possible == null && plural(attribute)) {
                    possible = new Fetch(path, false);
                }
                owner = target(owner, attribute);
            }
        }
        return possible;
    }

    /** Запасной сигнал только для внешней сущности без доступного описания. */
    public static boolean plural(String property) {
        return property.endsWith("List") || property.endsWith("Set") || property.endsWith("Collection")
                || property.endsWith("s") && !property.endsWith("us") && !property.endsWith("ss")
                && !property.endsWith("is");
    }
}
