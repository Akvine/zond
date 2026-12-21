package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.rules.files.DbSchema;
import ru.akvine.zond.rules.support.DirectProperties;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.DerivedQueries;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.RepositoryEntities;

import java.beans.Introspector;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Уникальность результата простой выборки без JOIN, объединений и преобразования ключа. */
public final class DatabaseStreamKeys {
    private static final Pattern SELECT = Pattern.compile(
            "(?is)^\\s*(?:select\\s+(\\w+)\\s+)?from\\s+([\\w.]+)\\s+(?:as\\s+)?(\\w+)(?:\\s+where\\s+(.+?))?\\s*$");
    private static final Pattern CONJUNCTION = Pattern.compile("(?i)\\s+and\\s+");
    private static final Pattern EQUALITY = Pattern.compile("(\\w+)\\.(\\w+)\\s*=\\s*(?::\\w+|\\?\\d+)");
    private static final Set<String> MANAGERS = Set.of("DataManager", "UnconstrainedDataManager");
    private final ScanContext context;

    public DatabaseStreamKeys(ScanContext context) {
        this.context = context;
    }

    public boolean proves(Expression source, String getter) {
        if (!getter.startsWith("get") || getter.length() <= 3) {
            return false;
        }
        String property = Introspector.decapitalize(getter.substring(3));
        if (source instanceof MethodCallExpr call) {
            if (isEntityList(call, property, getter)) {
                return true;
            }
            if (call.getScope().isPresent() && !call.getArguments().isEmpty()) {
                return repositorySelection(call, property, getter)
                        || JdbcStreamKeys.proves(context, call, property);
            }
        }
        return SequentialStreamKeys.proves(source, property);
    }

    private boolean repositorySelection(MethodCallExpr call, String property, String getter) {
        DerivedQueries.EntityFields entities = DerivedQueries.EntityFields.of(context);
        ProjectClasses classes = entities.classes();
        ClassOrInterfaceDeclaration repo = call.getScope()
                .flatMap(scope -> RepositoryEntities.repositoryOf(scope, classes))
                .filter(type -> Queries.isSpringDataRepository(type, classes)).orElse(null);
        if (repo == null) {
            return false;
        }
        ClassOrInterfaceDeclaration entity = RepositoryEntities.entityOf(repo, classes).orElse(null);
        MethodDeclaration method = MethodCalls.findCallee(call, repo).orElse(null);
        if (entity == null || method == null || method.getBody().isPresent()
                || Annotations.has(method, "EntityGraph") || !DirectProperties.directGetter(entity, property, getter)) {
            return false;
        }
        Optional<List<String>> fixed = equalities(method, entity);
        if (fixed.isEmpty()) {
            return false;
        }
        DerivedQueries.PropertyIndex fields = entities.forEntity(entity);
        List<String> properties = new ArrayList<>(fixed.get());
        properties.add(property);
        List<String> columns = new ArrayList<>();
        for (String name : properties) {
            EntityMapping.MappedField field = fields.fieldOf(name).orElse(null);
            if (field == null || !field.variable().getNameAsString().equals(name)
                    || Annotations.hasAny(field.field(), Set.of("Convert", "Formula", "ColumnTransformer"))) {
                return false;
            }
            columns.add(field.column());
        }
        return EntityMapping.tableName(entity, classes)
                .flatMap(name -> DbSchema.of(context).visibleFrom(entity).find(name))
                .filter(table -> table.guaranteesDistinct(columns)).isPresent();
    }

    private Optional<List<String>> equalities(MethodDeclaration method, ClassOrInterfaceDeclaration entity) {
        if (Queries.find(method).isEmpty()) {
            return DerivedQueries.parse(method.getNameAsString())
                    .filter(query -> query.parts().stream().noneMatch(DerivedQueries.Part::ignoreCase))
                    .flatMap(DerivedQueries.Query::equalityProperties);
        }
        Optional<String> text = Queries.find(method).filter(annotation -> !Queries.isNative(annotation))
                .flatMap(Queries::text);
        if (text.isEmpty()) {
            return Optional.empty();
        }
        Matcher select = SELECT.matcher(text.get());
        if (!select.matches() || !select.group(2).equals(entity.getNameAsString())
                || select.group(1) != null && !select.group(1).equals(select.group(3))) {
            return Optional.empty();
        }
        List<String> fixed = new ArrayList<>();
        if (select.group(4) != null) {
            for (String condition : CONJUNCTION.split(select.group(4))) {
                Matcher match = EQUALITY.matcher(condition);
                if (!match.matches() || !match.group(1).equals(select.group(3))) {
                    return Optional.empty();
                }
                fixed.add(match.group(2));
            }
        }
        return Optional.of(fixed);
    }

    // DataManager.load(Entity.class).all().list(): для внешних DTO с @Store гарантий локальной БД нет.
    private boolean isEntityList(MethodCallExpr source, String property, String getter) {
        if (!source.getNameAsString().equals("list") || !source.getArguments().isEmpty()
                || !(source.getScope().orElse(null) instanceof MethodCallExpr all)
                || !all.getNameAsString().equals("all") || !all.getArguments().isEmpty()
                || !(all.getScope().orElse(null) instanceof MethodCallExpr load)
                || !load.getNameAsString().equals("load") || load.getArguments().size() != 1
                || !(load.getArgument(0) instanceof ClassExpr literal) || !literal.getType().isClassOrInterfaceType()
                || load.getScope().flatMap(LocalTypes::typeOf).filter(MANAGERS::contains).isEmpty()) {
            return false;
        }
        ClassOrInterfaceDeclaration entity = DerivedQueries.EntityFields.of(context).classes()
                .resolve(literal.getType().asClassOrInterfaceType()).orElse(null);
        if (entity == null || !Annotations.has(entity, "Entity") || Annotations.hasAny(entity, Set.of("Store", "IdClass"))) {
            return false;
        }
        List<ClassOrInterfaceDeclaration> hierarchy = DirectProperties.hierarchy(entity);
        List<FieldDeclaration> ids = hierarchy.stream().flatMap(type -> type.getFields().stream())
                .filter(field -> Annotations.has(field, "Id")).toList();
        return ids.size() == 1 && ids.getFirst().getVariables().size() == 1
                && ids.getFirst().getVariable(0).getNameAsString().equals(property)
                && DirectProperties.directGetter(entity, property, getter);
    }
}
