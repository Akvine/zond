package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.performance.LazyRelationInMappingRule.Relation;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.FixedJpaPaths;
import ru.akvine.zond.rules.support.JpaProperties;
import ru.akvine.zond.rules.support.JpaUniqueConstraints;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.RepositoryFetch;

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** В рамках одной загрузки одна и та же ссылка обычно раскрывается один раз в контексте персистентности. */
public final class RelationCardinality {
    private static final Set<String> IDS = Set.of("Id", "EmbeddedId");
    private final Map<MethodCallExpr, Map<String, String>> restrictions = new IdentityHashMap<>();
    private final Map<MethodCallExpr, Map<String, Bound>> bounds = new IdentityHashMap<>();
    private final ScanContext context;
    private final ProjectClasses classes;

    public enum Bound {
        ONE, FILTERED, UNKNOWN
    }

    public RelationCardinality(ScanContext context, ProjectClasses classes) {
        this.context = context;
        this.classes = classes;
    }

    public Bound of(MethodCallExpr query, Relation relation, String path) {
        if (query == null) {
            return Bound.UNKNOWN;
        }
        return bounds.computeIfAbsent(query, ignored -> new HashMap<>())
                .computeIfAbsent(path, ignored -> estimate(query, relation, path));
    }

    public Bound estimate(MethodCallExpr query, Relation relation, String path) {
        Map<String, String> fixed = restrictions.computeIfAbsent(query,
                call -> RepositoryFetch.jpql(call, classes).map(FixedJpaPaths::of).orElse(Map.of()));
        if (fixed.isEmpty()) {
            return Bound.UNKNOWN;
        }
        ClassOrInterfaceDeclaration entity = root(query, relation, path);
        if (entity == null) {
            return Bound.UNKNOWN;
        }
        if (single(entity, fixed, "")) {
            return Bound.ONE;
        }
        String prefix = "";
        for (String part : path.split("\\.")) {
            String name = prefix + part.toLowerCase(Locale.ROOT);
            if (fixed.containsKey(name)) {
                return Bound.ONE;
            }
            prefix = name + ".";
            if (!restricted(fixed, prefix) || collection(entity, part)) {
                return Bound.UNKNOWN;
            }
            entity = JpaProperties.typeOf(entity, List.of(part), classes).orElse(null);
            if (entity == null) {
                return Bound.FILTERED;
            }
            if (single(entity, fixed, prefix)) {
                return Bound.ONE;
            }
        }
        return Bound.FILTERED;
    }

    public ClassOrInterfaceDeclaration root(MethodCallExpr query, Relation relation, String path) {
        if (path.equals(relation.field())) {
            return classes.find(relation.entity()).orElse(null);
        }
        if (query.getNameAsString().equals("createQuery") && query.getArguments().size() > 1
                && query.getArgument(1).isClassExpr()) {
            return query.getArgument(1).asClassExpr().getType().toClassOrInterfaceType().flatMap(classes::resolve).orElse(null);
        }
        return query.getScope().flatMap(scope -> RepositoryEntities.entityOf(scope, classes)).orElse(null);
    }

    public static boolean restricted(Map<String, String> fixed, String prefix) {
        return fixed.keySet().stream().anyMatch(name -> name.startsWith(prefix));
    }

    public boolean collection(ClassOrInterfaceDeclaration type, String property) {
        Set<String> many = Set.of("OneToMany", "ManyToMany", "ElementCollection");
        ClassOrInterfaceDeclaration owner = type;
        for (int step = 0; owner != null && step < 12; step++, owner = classes.parent(owner).orElse(null)) {
            if (owner.getFieldByName(property).filter(field -> Annotations.hasAny(field, many)).isPresent()
                    || owner.getMethods().stream().anyMatch(method ->
                    property.equals(RelationPaths.property(method.getNameAsString())) && Annotations.hasAny(method, many))) {
                return true;
            }
        }
        return false;
    }

    public boolean single(ClassOrInterfaceDeclaration type, Map<String, String> values, String prefix) {
        Set<String> identifiers = new HashSet<>();
        Set<String> selected = new HashSet<>();
        ClassOrInterfaceDeclaration owner = type;
        for (int step = 0; owner != null && step < 12; step++, owner = classes.parent(owner).orElse(null)) {
            for (FieldDeclaration field : owner.getFields()) {
                String name = field.getVariable(0).getNameAsString().toLowerCase(Locale.ROOT);
                if (Annotations.hasAny(field, IDS)) {
                    identifiers.add(name);
                }
                if (equalValue(values, prefix + name)) {
                    if (unique(field)) {
                        return true;
                    }
                    selected.add(name);
                }
            }
            for (MethodDeclaration method : owner.getMethods()) {
                String getter = method.getNameAsString();
                if (method.isStatic() || !method.getParameters().isEmpty() || !getter.startsWith("get") || getter.length() <= 3) {
                    continue;
                }
                String name = getter.substring(3).toLowerCase(Locale.ROOT);
                if (Annotations.hasAny(method, IDS)) {
                    identifiers.add(name);
                }
                if (equalValue(values, prefix + name)) {
                    if (unique(method)) {
                        return true;
                    }
                    selected.add(name);
                }
            }
        }
        if (!identifiers.isEmpty() && selected.containsAll(identifiers)) {
            return true;
        }
        if (selected.isEmpty()) {
            return false;
        }
        DbSchema.Table table = EntityMapping.primaryTableName(type, classes)
                .flatMap(name -> DbSchema.of(context).visibleFrom(type).findDeclaredTable(name)).orElse(null);
        Set<String> columns = new HashSet<>();
        for (EntityMapping.MappedField field : EntityMapping.fields(type, classes)) {
            if (selected.contains(field.variable().getNameAsString().toLowerCase(Locale.ROOT))) {
                columns.add(field.column().toLowerCase(Locale.ROOT));
            }
        }
        if (table == null || table.isOpaque() || table.isAmbiguous()) {
            return JpaUniqueConstraints.covers(type, columns);
        }
        return table.declaredUniqueKeys().stream()
                .anyMatch(key -> key.stream().allMatch(name -> columns.contains(name.toLowerCase(Locale.ROOT))));
    }

    public static boolean equalValue(Map<String, String> values, String key) {
        String value = values.get(key);
        return value != null && !value.equals("null");
    }

    public static boolean unique(NodeWithAnnotations<?> member) {
        return Annotations.find(member, Set.of("Column", "JoinColumn")).filter(RelationMappings::jpa)
                .filter(annotation -> "true".equals(Evidence.member(annotation, "unique"))).isPresent();
    }
}
