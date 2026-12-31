package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.JpaProperties;
import ru.akvine.zond.rules.support.JpqlPaths;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Отображение свойств сущности, унаследованных полей и частей EmbeddedId на колонки миграций. */
public final class EntityColumns {
    private static final Set<String> ASSOCIATIONS = Set.of("ManyToOne", "OneToOne", "OneToMany");
    private static final Set<String> BOOLEANS = Set.of("boolean", "Boolean");
    private final Map<ClassOrInterfaceDeclaration, Mapping> mappings = new IdentityHashMap<>();
    private final ProjectClasses classes;
    private final JpqlPaths entities;

    public record Link(ClassOrInterfaceDeclaration target, String mappedBy, String referenced) {
    }

    /** Не храним всю сущность в хешируемых ключах запросов. Связи разрешаются только при использовании. */
    public static final class Mapping {
        private final String table;
        private final Map<String, String> fields;
        private final Map<String, Link> links;
        private final Set<String> flags;
        private final String identifier;

        public Mapping(String table, Map<String, String> fields) {
            this(table, fields, Map.of(), Set.of(), "");
        }

        public Mapping(String table, Map<String, String> fields, Map<String, Link> links,
                       Set<String> flags, String identifier) {
            this.table = table;
            this.fields = Map.copyOf(fields);
            this.links = Map.copyOf(links);
            this.flags = Set.copyOf(flags);
            this.identifier = identifier;
        }

        public String table() {
            return table;
        }

        public Map<String, String> fields() {
            return fields;
        }

        public Link link(String name) {
            return links.get(name);
        }

        public boolean flag(String name) {
            return flags.contains(name);
        }

        public String identifier() {
            return identifier;
        }

        public String column(String field) {
            String direct = fields.get(field);
            if (direct == null && field.endsWith(".id")) {
                String property = field.substring(0, field.length() - 3);
                Link link = link(property);
                if (link != null && link.referenced().isEmpty() && link.mappedBy().isEmpty()) {
                    return fields.get(property);
                }
            }
            return direct;
        }
    }

    public EntityColumns(ProjectClasses classes) {
        this.classes = classes;
        entities = new JpqlPaths(classes);
    }

    public Optional<Mapping> resolve(String target) {
        return entities.resolve(target, new JpqlPaths.Scope(null)).map(this::map);
    }

    public Mapping map(ClassOrInterfaceDeclaration type) {
        return mappings.computeIfAbsent(type, this::build);
    }

    public Mapping build(ClassOrInterfaceDeclaration entity) {
        String table = EntityMapping.tableName(entity, classes).map(DbSchema::name).orElse("");
        Map<String, String> fields = new HashMap<>();
        Map<String, Link> links = new HashMap<>();
        Set<String> flags = new HashSet<>();
        List<String> identifiers = new java.util.ArrayList<>();
        ClassOrInterfaceDeclaration current = entity;
        for (int depth = 0; depth < 16 && current != null; depth++) {
            for (EntityMapping.MappedField field : EntityMapping.fields(current, classes)) {
                String column = DbSchema.name(field.column());
                fields.putIfAbsent(field.variable().getNameAsString(), column);
                if (BOOLEANS.contains(LocalTypes.typeName(field.variable().getType()))) {
                    flags.add(column);
                }
                if (Annotations.has(field.field(), "Id")) {
                    identifiers.add(column);
                }
            }
            for (FieldDeclaration field : current.getFields()) {
                if (Annotations.hasAny(field, ASSOCIATIONS) && !Annotations.has(field, "JoinColumns")
                        && !Annotations.has(field, "JoinTable")) {
                    mapLinks(links, entity, field);
                }
                if (Annotations.has(field, "EmbeddedId") && !Annotations.has(field, "AttributeOverride")
                        && !Annotations.has(field, "AttributeOverrides")) {
                    mapEmbeddedKey(fields, field);
                }
            }
            current = classes.parent(current).filter(type -> Annotations.has(type, "MappedSuperclass")).orElse(null);
        }
        return new Mapping(table, fields, links, flags, identifiers.size() == 1 ? identifiers.getFirst() : "");
    }

    public void mapLinks(Map<String, Link> links, ClassOrInterfaceDeclaration entity, FieldDeclaration field) {
        String inverse = Annotations.find(field, ASSOCIATIONS)
                .flatMap(value -> EntityMapping.member(value, "mappedBy")).orElse("");
        String column = Annotations.find(field, "JoinColumn")
                .flatMap(value -> EntityMapping.member(value, "referencedColumnName")).map(DbSchema::name).orElse("");
        for (VariableDeclarator variable : field.getVariables()) {
            String name = variable.getNameAsString();
            JpaProperties.typeOf(entity, List.of(name), classes)
                    .filter(target -> Annotations.has(target, "Entity"))
                    .ifPresent(target -> links.putIfAbsent(name, new Link(target, inverse, column)));
        }
    }

    public void mapEmbeddedKey(Map<String, String> fields, FieldDeclaration field) {
        for (VariableDeclarator id : field.getVariables()) {
            classes.find(LocalTypes.typeName(id.getType())).filter(type -> Annotations.has(type, "Embeddable"))
                    .ifPresent(type -> {
                        for (EntityMapping.MappedField part : EntityMapping.fields(type, classes)) {
                            String path = id.getNameAsString() + "." + part.variable().getNameAsString();
                            fields.putIfAbsent(path, DbSchema.name(part.column()));
                        }
                    });
        }
    }
}
