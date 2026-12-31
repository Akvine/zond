package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.DerivedQueries;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Каждая альтернатива удаления должна фиксировать целый ключ, а не только его первый столбец. */
public final class DeleteKeys {
    private static final Set<String> WITHOUT_PARAMETER = Set.of("IsTrue", "True", "IsFalse", "False",
            "IsNull", "Null", "IsNotNull", "NotNull", "IsEmpty", "Empty", "IsNotEmpty", "NotEmpty");
    private static final Set<String> REQUIRED = Set.of("Id", "EmbeddedId", "NotNull", "NonNull");
    private final ScanContext context;
    private final ProjectClasses classes;
    private final DeleteArguments arguments;
    private final RelationCardinality cardinality;

    public DeleteKeys(ScanContext context, ProjectClasses classes, DeleteArguments arguments) {
        this.context = context;
        this.classes = classes;
        this.arguments = arguments;
        cardinality = new RelationCardinality(context, classes);
    }

    public boolean limited(MethodDeclaration method, ClassOrInterfaceDeclaration entity) {
        List<List<DerivedQueries.Criterion>> paths = DerivedQueries.branches(method.getNameAsString());
        if (entity == null || paths.isEmpty() || paths.size() > IterationBounds.SMALL_INPUT) {
            return false;
        }
        int parameter = 0;
        for (List<DerivedQueries.Criterion> path : paths) {
            Map<String, String> fixed = new HashMap<>();
            boolean list = false;
            for (DerivedQueries.Criterion term : path) {
                DerivedQueries.Part part = term.part();
                if (!part.ignoreCase() && parameter < method.getParameters().size()) {
                    if (part.operator() == DerivedQueries.Operator.EQUALS
                            && required(method, parameter, entity, part.property())) {
                        fixed.put(part.property().toLowerCase(Locale.ROOT), "=");
                    } else if (part.operator() == DerivedQueries.Operator.IN && paths.size() == 1 && !list
                            && arguments.small(method, parameter)) {
                        fixed.put(part.property().toLowerCase(Locale.ROOT), "in");
                        list = true;
                    }
                }
                parameter += arity(term.keyword());
            }
            if (fixed.isEmpty() || !cardinality.single(entity, fixed, "")) {
                return false;
            }
        }
        return true;
    }

    public boolean required(MethodDeclaration method, int index, ClassOrInterfaceDeclaration entity, String property) {
        if (method.getParameter(index).getType().isPrimitiveType() || Annotations.hasAny(method.getParameter(index), REQUIRED)) {
            return true;
        }
        ClassOrInterfaceDeclaration owner = entity;
        for (int step = 0; owner != null && step < 12; step++, owner = classes.parent(owner).orElse(null)) {
            if (owner.getFieldByName(property).filter(field -> Annotations.hasAny(field, REQUIRED)
                    || field.getElementType().isPrimitiveType()
                    || Annotations.find(field, Set.of("Column", "JoinColumn")).filter(RelationMappings::jpa)
                    .filter(mapping -> "false".equals(Evidence.member(mapping, "nullable"))).isPresent()).isPresent()) {
                return true;
            }
            for (MethodDeclaration getter : owner.getMethods()) {
                if (property.equals(RelationPaths.property(getter.getNameAsString())) && (Annotations.hasAny(getter, REQUIRED)
                        || Annotations.find(getter, Set.of("Column", "JoinColumn")).filter(RelationMappings::jpa)
                        .filter(mapping -> "false".equals(Evidence.member(mapping, "nullable"))).isPresent())) {
                    return true;
                }
            }
        }
        EntityMapping.MappedField field = DerivedQueries.EntityFields.of(context).forEntity(entity).fieldOf(property).orElse(null);
        if (field != null && EntityMapping.primaryTableName(entity, classes)
                .flatMap(name -> DbSchema.of(context).visibleFrom(entity).findDeclaredTable(name))
                .filter(table -> !table.isOpaque() && !table.isAmbiguous())
                .flatMap(table -> table.findDeclaredColumn(field.column())).filter(DbSchema.Column::notNull).isPresent()) {
            return true;
        }
        // Spring Data превращает равенство с null в IS NULL. Обычный UNIQUE допускает несколько таких строк.
        return arguments.nonNull(method, index);
    }

    public static int arity(String keyword) {
        if (WITHOUT_PARAMETER.contains(keyword)) {
            return 0;
        }
        return keyword.equals("Between") || keyword.equals("IsBetween") ? 2 : 1;
    }
}
