package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;

import java.beans.Introspector;
import java.util.Locale;
import java.util.Set;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.JpaEntities;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.SqlTokens;

/** Массовый UPDATE должен изменить версию, иначе следующая запись устаревшей копии сможет пройти. */
public final class VersionedBulkUpdates {
    private VersionedBulkUpdates() {
    }

    public record Version(String property, String column) {
    }

    public static void inspect(Review scan) {
        HibernateMappings mappings = HibernateMappings.of(scan);
        if (mappings.entities().isEmpty()) {
            return;
        }
        for (SqlSources.Query query : SqlSources.of(scan.context())) {
            inspect(scan, mappings, query);
        }
    }

    public static void inspect(Review scan, HibernateMappings mappings, SqlSources.Query query) {
        String text = query.text();
        Node site = query.node().orElse(null);
        AnnotationExpr annotation = site == null ? null : site.findAncestor(AnnotationExpr.class).orElse(null);
        if (annotation != null && annotation.getName().getIdentifier().startsWith("SQL")) {
            return;
        }
        if (text.contains("#{#entityName}") && !query.nativeSql() && annotation != null) {
            ClassOrInterfaceDeclaration entity = annotation.findAncestor(ClassOrInterfaceDeclaration.class)
                    .flatMap(repo -> RepositoryEntities.entityOf(repo, mappings.classes())).orElse(null);
            if (entity == null) {
                return;
            }
            String name = HibernateMappings.jpa(entity, "Entity")
                    .map(value -> mappings.stringOr(value, "name", entity.getNameAsString())).orElse("");
            text = text.replace("#{#entityName}", name);
        }
        String command = text.stripLeading();
        if (!command.regionMatches(true, 0, "update", 0, 6) && !command.regionMatches(true, 0, "with", 0, 4)
                && !command.startsWith("/*") && !command.startsWith("--")) {
            return;
        }
        SqlTokens tokens = SqlTokens.parse(text);
        int update = tokens.command();
        int first = update + 1;
        if (!tokens.singleStatement() || !tokens.is(update, "update") || !tokens.identifier(first)
                || !query.nativeSql() && (update != 0 || tokens.is(first, "versioned"))) {
            return;
        }
        if (query.nativeSql() && tokens.is(first, "only")) {
            first++;
        }
        int last = tokens.qualifiedNameEnd(first);
        int set = tokens.find(last + 1, 0, "set");
        if (set < last + 1 || set > last + 3 || set == last + 3 && !tokens.is(last + 1, "as")) {
            return;
        }
        ClassOrInterfaceDeclaration target = query.nativeSql()
                ? mappings.byTable(tokens, first).orElse(null)
                : OrmCalls.root(text, mappings, false).orElse(null);
        if (target == null) {
            return;
        }
        Version version = findVersion(target, mappings);
        if (version == null) {
            return;
        }
        String key = query.nativeSql() ? version.column() : version.property();
        VersionAssignments assignments = new VersionAssignments(tokens, tokens.name(set - 1), key.toLowerCase(Locale.ROOT));
        if (key.isEmpty() || !assignments.preservesVersion(set + 1)) {
            return;
        }
        String message = "В UPDATE для " + target.getNameAsString() + " не изменяется " + key
                + ". Проверка версии только в WHERE не мешает позднее сохранить устаревшую копию."
                + " Измените версию вместе с данными и проверьте число обновлённых строк.";
        if (site == null) {
            scan.report(query.file(), query.line(), message);
        } else {
            Node location = annotation == null ? site : annotation.findAncestor(MethodDeclaration.class).orElse(null);
            scan.report(location == null ? site : location, message);
        }
    }

    public static Version findVersion(ClassOrInterfaceDeclaration entity, HibernateMappings mappings) {
        ClassOrInterfaceDeclaration owner = entity;
        for (int i = 0; i < 16 && owner != null; i++) {
            for (FieldDeclaration field : owner.getFields()) {
                if (!field.isStatic() && !field.isTransient() && HibernateMappings.jpa(field, "Version").isPresent()) {
                    return version(entity, owner, field, field.getVariable(0).getNameAsString(), mappings);
                }
            }
            for (MethodDeclaration method : owner.getMethods()) {
                String name = method.getNameAsString();
                if (!method.isStatic() && method.getParameters().isEmpty() && name.startsWith("get") && name.length() > 3
                        && HibernateMappings.jpa(method, "Version").isPresent()) {
                    return version(entity, owner, method, Introspector.decapitalize(name.substring(3)), mappings);
                }
            }
            owner = mappings.classes().parent(owner).filter(type -> HibernateMappings.jpa(type, "MappedSuperclass").isPresent()
                    || HibernateMappings.jpa(type, "Entity").isPresent()).orElse(null);
        }
        return null;
    }

    public static Version version(ClassOrInterfaceDeclaration entity, ClassOrInterfaceDeclaration owner,
                                  NodeWithAnnotations<?> member, String property, HibernateMappings mappings) {
        String inferred = EntityMapping.snakeCase(property);
        String column = HibernateMappings.jpa(member, "Column")
                .map(mapping -> mappings.stringOr(mapping, "name", inferred)).orElse(inferred);
        for (int depth = 0; depth < 16 && entity != null && entity != owner; depth++) {
            for (AnnotationExpr annotation : entity.getAnnotations()) {
                if (!JpaEntities.persistenceAnnotation(annotation)) {
                    continue;
                }
                String name = annotation.getName().getIdentifier();
                if (name.equals("AttributeOverride") && overrides(annotation, property, mappings)) {
                    return overridden(annotation, property, inferred, mappings);
                }
                if (name.equals("AttributeOverrides")) {
                    for (Expression value : AnnotationValues.expressions(annotation, Set.of("value"))) {
                        if (value instanceof AnnotationExpr nested && overrides(nested, property, mappings)) {
                            return overridden(nested, property, inferred, mappings);
                        }
                    }
                }
            }
            entity = mappings.classes().parent(entity).orElse(null);
        }
        return new Version(property, HibernateMappings.normalize(column));
    }

    public static boolean overrides(AnnotationExpr annotation, String property, HibernateMappings mappings) {
        return mappings.member(annotation, "name").filter(property::equals).isPresent();
    }

    public static Version overridden(AnnotationExpr override, String property, String inferred, HibernateMappings mappings) {
        String column = Queries.member(override, "column").filter(AnnotationExpr.class::isInstance)
                .map(AnnotationExpr.class::cast).map(mapping -> mappings.stringOr(mapping, "name", inferred))
                .map(HibernateMappings::normalize).orElse("");
        return new Version(property, column);
    }
}
