package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.files.ExpressionIndexes;
import ru.akvine.zond.rules.files.IndexFilter;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.DerivedQueries;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.RepositoryEntities;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Для каждой ветви запроса по имени метода нужен хотя бы один доступный индекс.
 * Условия IgnoreCase для строк в Spring Data JPA используют UPPER, а не исходное значение. */
public final class DerivedAccess {
    private static final Set<String> KEYS = Set.of("Id", "EmbeddedId");
    private static final Set<String> SUFFIX = Set.of("Containing", "IsContaining", "Contains", "EndingWith",
            "IsEndingWith", "EndsWith");
    private static final Set<String> FLAGS = Set.of("boolean", "Boolean");
    private final DerivedQueries.PropertyIndex fields;
    private final DbSchema.Table table;
    private final ExpressionIndexes expressions;

    public record Risk(IndexAccess.Kind kind, String detail) {
    }

    public DerivedAccess(DerivedQueries.PropertyIndex fields, DbSchema.Table table, ExpressionIndexes expressions) {
        this.fields = fields;
        this.table = table;
        this.expressions = expressions;
    }

    public static List<IndexAccess.Issue> collect(ScanContext context) {
        DbSchema schema = DbSchema.of(context);
        if (schema.isEmpty()) {
            return List.of();
        }
        DerivedQueries.EntityFields entities = DerivedQueries.EntityFields.of(context);
        ExpressionIndexes expressions = ExpressionIndexes.of(context);
        List<IndexAccess.Issue> issues = new ArrayList<>();
        for (SourceFile file : context.sources()) {
            for (ClassOrInterfaceDeclaration type : file.nodesOf(ClassOrInterfaceDeclaration.class)) {
                if (!Queries.isSpringDataRepository(type, entities.classes())) {
                    continue;
                }
                ClassOrInterfaceDeclaration entity = RepositoryEntities.entityOf(type, entities.classes()).orElse(null);
                if (entity == null) {
                    continue;
                }
                DbSchema.Table table = EntityMapping.tableName(entity, entities.classes())
                        .flatMap(schema.visibleFrom(file.path())::find).filter(t -> !t.isOpaque()).orElse(null);
                if (table != null) {
                    DerivedAccess access = new DerivedAccess(entities.forEntity(entity), table, expressions.visibleFrom(file.path()));
                    for (MethodDeclaration method : type.getMethods()) {
                        access.inspect(file, method).ifPresent(issues::add);
                    }
                }
            }
        }
        return issues;
    }

    public Optional<IndexAccess.Issue> inspect(SourceFile file, MethodDeclaration method) {
        if (Queries.find(method).isPresent() || method.getBody().isPresent() || method.isStatic()
                || Annotations.has(method, "NativeQuery") || Annotations.has(method, "Procedure")) {
            return Optional.empty();
        }
        List<List<DerivedQueries.Criterion>> paths = DerivedQueries.branches(method.getNameAsString());
        for (List<DerivedQueries.Criterion> branch : paths) {
            Risk risk = analyze(method.getNameAsString(), branch);
            if (risk != null) {
                int line = method.getName().getBegin().map(pos -> pos.line).orElse(1);
                return Optional.of(new IndexAccess.Issue(file.path(), line, risk.kind(), risk.detail(), paths.size() > 1));
            }
        }
        return Optional.empty();
    }

    public Risk analyze(String method, List<DerivedQueries.Criterion> branch) {
        List<String> plain = new ArrayList<>();
        List<String> normalized = new ArrayList<>();
        Set<IndexFilter.Fact> facts = new HashSet<>();
        boolean substring = false;
        for (DerivedQueries.Criterion criterion : branch) {
            DerivedQueries.Part part = criterion.part();
            EntityMapping.MappedField field = fields.fieldOf(part.property()).orElse(null);
            if (field == null || Annotations.hasAny(field.field(), KEYS)) {
                return null;
            }
            String column = table.find(field.column()).map(DbSchema.Column::name).orElse(null);
            if (column == null) {
                return null;
            }
            String type = LocalTypes.typeName(field.variable().getType());
            String keyword = criterion.keyword();
            if (FLAGS.contains(type)) {
                if (keyword.endsWith("True") || keyword.endsWith("False")) {
                    facts.add(new IndexFilter.Fact(column, Boolean.toString(keyword.endsWith("True"))));
                }
            } else if (keyword.equals("Null") || keyword.equals("IsNull")) {
                facts.add(new IndexFilter.Fact(column, IndexFilter.IS_NULL));
                plain.add(column);
            } else if (keyword.equals("NotNull") || keyword.equals("IsNotNull")) {
                facts.add(new IndexFilter.Fact(column, IndexFilter.NON_NULL));
            } else if (type.equals("String") && SUFFIX.contains(keyword)) {
                substring = true;
            } else if (part.operator() != DerivedQueries.Operator.OTHER) {
                facts.add(new IndexFilter.Fact(column, IndexFilter.NON_NULL));
                if (part.ignoreCase() && type.equals("String")) {
                    normalized.add(column);
                } else {
                    plain.add(column);
                }
            }
        }
        if (table.hasIndexOn(plain, facts) || normalized.stream().anyMatch(name -> expressions.covers(table.name(), name, "upper", facts))) {
            return null;
        }
        if (!plain.isEmpty()) {
            String target = plain.size() == 1 ? "колонки '" + plain.getFirst() + "'" : "колонок " + String.join(", ", plain);
            return new Risk(IndexAccess.Kind.DERIVED, "Метод '" + method + "' использует фильтр для " + target
                    + " таблицы '" + table.name() + "'.");
        }
        if (substring) {
            return new Risk(IndexAccess.Kind.WILDCARD, "");
        }
        if (!normalized.isEmpty()) {
            return new Risk(IndexAccess.Kind.EXPRESSION, "upper [" + table.name() + "." + normalized.getFirst() + "]");
        }
        return null;
    }
}
