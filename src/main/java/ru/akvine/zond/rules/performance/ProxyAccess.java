package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.springframework.util.StringUtils;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Hibernate может вернуть идентификатор без загрузки. Учитываем реальный @Id и настройки совместимости JPA. */
public final class ProxyAccess {
    private static final Set<String> IDENTIFIER = Set.of("Id", "EmbeddedId");
    private static final Set<String> GENERATED = Set.of("EqualsAndHashCode", "Data", "Value");
    private final Map<String, Metadata> known = new HashMap<>();
    private final ProjectClasses classes;
    private final boolean strict;

    public record Metadata(String identifier, boolean identityEquality) {
    }

    public ProxyAccess(ProjectClasses classes, SpringConditions settings) {
        this.classes = classes;
        strict = setting(settings, "hibernate.jpa.compliance.proxy")
                .or(() -> setting(settings, "hibernate.jpa.compliance")).map(Boolean::parseBoolean).orElse(false);
    }

    public static Optional<String> setting(SpringConditions settings, String property) {
        return settings.setting("spring.jpa.properties." + property).or(() -> settings.setting(property));
    }

    public boolean safe(String entity, String method) {
        if (method.equals("getClass") || method.equals("getHibernateLazyInitializer")) {
            return true;
        }
        if (entity == null) {
            return !strict && method.equals("getId");
        }
        if (method.startsWith("get") || method.equals("equals") || method.equals("hashCode")) {
            Metadata metadata = known.computeIfAbsent(entity, this::metadata);
            if (method.equals("equals") || method.equals("hashCode")) {
                return metadata.identityEquality();
            }
            return !strict && method.equals(metadata.identifier());
        }
        return false;
    }

    public Metadata metadata(String name) {
        Set<String> identifiers = new HashSet<>();
        ClassOrInterfaceDeclaration type = classes.find(name).orElse(null);
        boolean identity = type != null;
        for (int step = 0; type != null && step < 12; step++) {
            if (Annotations.hasAny(type, GENERATED)) {
                identity = false;
            }
            for (FieldDeclaration field : type.getFields()) {
                if (Annotations.find(field, IDENTIFIER).filter(RelationMappings::jpa).isPresent()) {
                    identifiers.add("get" + StringUtils.capitalize(field.getVariable(0).getNameAsString()));
                }
            }
            for (MethodDeclaration method : type.getMethods()) {
                if (Annotations.find(method, IDENTIFIER).filter(RelationMappings::jpa).isPresent()) {
                    identifiers.add(method.getNameAsString());
                }
                if (method.getNameAsString().equals("equals") && method.getParameters().size() == 1) {
                    identity = false;
                }
            }
            ClassOrInterfaceDeclaration parent = classes.parent(type).orElse(null);
            if (parent == null && !type.getExtendedTypes().isEmpty()) {
                identity = false;
            }
            type = parent;
        }
        String id = identifiers.isEmpty() ? "getId" : identifiers.size() == 1 ? identifiers.iterator().next() : null;
        return new Metadata(id, identity);
    }
}
