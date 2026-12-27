package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;

import java.beans.Introspector;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Review;

/** Позиции JDBC в @SQLDelete определяются отображением сущности, а не порядком полей Java. */
public final class DeleteBindings {
    private static final Set<String> SPECIAL = Set.of("SecondaryTable", "SecondaryTables", "SQLDeletes",
            "OptimisticLocking", "Inheritance", "AttributeOverride", "AttributeOverrides", "RowId");
    private static final Set<String> UNSUPPORTED = Set.of("EmbeddedId", "PartitionKey", "TenantId", "JoinColumns");

    private DeleteBindings() {
    }

    public static void inspect(Review scan, boolean order) {
        HibernateMappings mappings = HibernateMappings.of(scan);
        for (ClassOrInterfaceDeclaration type : mappings.entities()) {
            AnnotationExpr delete = HibernateMappings.hibernate(type, "SQLDelete").orElse(null);
            if (delete == null || Queries.member(delete, "table").isPresent()
                    || Queries.member(delete, "callable").isPresent() && !HibernateMappings.flag(delete, "callable", false)) {
                continue;
            }
            HibernateSql sql = mappings.member(delete, "sql").map(HibernateSql::parse).orElse(null);
            if (sql == null || !(sql.tokens().is(0, "delete") || sql.tokens().is(0, "update"))) {
                continue;
            }
            OptionalInt arity = sql.arity();
            Columns columns = columns(type, mappings);
            if (columns == null || arity.isEmpty()) {
                continue;
            }
            if (!order && columns.count() != arity.getAsInt()) {
                scan.report(delete, "Ожидается " + columns.count() + " параметров JDBC, найдено " + arity.getAsInt()
                        + ". Hibernate передаёт ключ (" + String.join(", ", columns.ids()) + ")"
                        + (columns.version().isEmpty() ? "." : ", затем @Version (" + columns.version() + ")."));
            } else if (order && columns.count() == arity.getAsInt() && columns.misordered(sql.boundColumns())) {
                scan.report(delete, "Сначала передаётся идентификатор " + columns.ids().getFirst()
                        + ", затем версия " + columns.version() + ". Фактический порядок в WHERE — "
                        + String.join(", ", sql.boundColumns()) + ". Удаление может не затронуть нужную строку.");
            }
        }
    }

    public record Columns(List<String> ids, String version) {
        public int count() {
            return ids.size() + (version.isEmpty() ? 0 : 1);
        }

        public boolean misordered(List<String> names) {
            if (names.size() != 2 || ids.size() != 1 || version.isEmpty()) {
                return false;
            }
            String id = ids.getFirst();
            return !id.equals(version) && names.stream().allMatch(name -> id.equals(name) || version.equals(name))
                    && (!names.getFirst().equals(id) || !names.getLast().equals(version));
        }
    }

    private static Columns columns(ClassOrInterfaceDeclaration type, HibernateMappings mappings) {
        List<String> ids = new ArrayList<>();
        List<String> versions = new ArrayList<>();
        ClassOrInterfaceDeclaration owner = type;
        for (int depth = 0; owner != null; depth++) {
            if (depth > 16 || Annotations.hasAny(owner, SPECIAL)
                    || owner != type && HibernateMappings.jpa(owner, "MappedSuperclass").isEmpty()) {
                return null;
            }
            for (FieldDeclaration field : owner.getFields()) {
                if (!field.isStatic() && !field.isTransient()
                        && !add(field, field.getVariable(0).getNameAsString(), mappings, ids, versions)) {
                    return null;
                }
            }
            for (MethodDeclaration getter : owner.getMethods()) {
                if (getter.isStatic() || !getter.getParameters().isEmpty()) {
                    continue;
                }
                String name = getter.getNameAsString();
                String property = name.startsWith("get") ? Introspector.decapitalize(name.substring(3)) : name;
                if (!add(getter, property, mappings, ids, versions)) {
                    return null;
                }
            }
            if (owner.getExtendedTypes().isEmpty()) {
                break;
            }
            owner = mappings.classes().parent(owner).orElse(null);
            if (owner == null) {
                return null;
            }
        }
        if (ids.isEmpty() || versions.size() > 1 || ids.size() > 1 && !Annotations.has(type, "IdClass")) {
            return null;
        }
        return new Columns(List.copyOf(ids), versions.isEmpty() ? "" : versions.getFirst());
    }

    private static boolean add(NodeWithAnnotations<?> member, String name, HibernateMappings mappings,
                               List<String> ids, List<String> versions) {
        if (Annotations.hasAny(member, UNSUPPORTED)) {
            return false;
        }
        boolean key = HibernateMappings.jpa(member, "Id").isPresent();
        if (!key && HibernateMappings.jpa(member, "Version").isEmpty()) {
            return true;
        }
        if (Annotations.hasAny(member, Set.of("OneToOne", "ManyToOne", "CompositeType", "Embedded"))
                || member instanceof FieldDeclaration field && field.getVariables().size() != 1) {
            return false;
        }
        String inferred = EntityMapping.snakeCase(name);
        String column = HibernateMappings.jpa(member, "Column")
                .map(mapping -> mappings.stringOr(mapping, "name", inferred)).orElse(inferred);
        if (column.isBlank()) {
            return false;
        }
        (key ? ids : versions).add(HibernateMappings.normalize(column));
        return true;
    }
}
