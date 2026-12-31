package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.files.DbSchema;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Имена ограничений и сами колонки в @Table занимают разные атрибуты. */
public final class JpaUniqueConstraints {
    private JpaUniqueConstraints() {
    }

    public static boolean covers(ClassOrInterfaceDeclaration entity, Collection<String> columns) {
        AnnotationExpr table = Annotations.find(entity, "Table")
                .filter(annotation -> AnnotationOrigin.matches(annotation, "jakarta.persistence")
                        || AnnotationOrigin.matches(annotation, "javax.persistence")).orElse(null);
        if (table == null || columns.isEmpty()) {
            return false;
        }
        Set<String> selected = new HashSet<>();
        for (String column : columns) {
            selected.add(DbSchema.name(column));
        }
        for (AnnotationExpr annotation : table.findAll(AnnotationExpr.class)) {
            String name = annotation.getName().getIdentifier();
            if (name.equals("UniqueConstraint") && coversKey(annotation, selected)
                    || name.equals("Index") && coversIndex(annotation, selected)) {
                return true;
            }
        }
        return false;
    }

    public static boolean coversKey(AnnotationExpr key, Set<String> selected) {
        Expression names = Queries.member(key, "columnNames").orElse(null);
        if (names == null) {
            return false;
        }
        List<Expression> entries = names.isArrayInitializerExpr() ? names.asArrayInitializerExpr().getValues() : List.of(names);
        return !entries.isEmpty() && entries.stream().allMatch(entry -> StringLiterals.textOf(entry)
                .map(DbSchema::name).filter(selected::contains).isPresent());
    }

    public static boolean coversIndex(AnnotationExpr index, Set<String> selected) {
        if (!Queries.member(index, "unique").flatMap(ConstantValues::condition).orElse(false)
                || Queries.member(index, "options").isPresent()) {
            return false;
        }
        String list = EntityMapping.member(index, "columnList").orElse("");
        for (String item : list.split(",", -1)) {
            String column = item.trim().replaceFirst("(?i)\\s+(asc|desc)$", "");
            if (column.isBlank() || !selected.contains(DbSchema.name(column))) {
                return false;
            }
        }
        return true;
    }
}
