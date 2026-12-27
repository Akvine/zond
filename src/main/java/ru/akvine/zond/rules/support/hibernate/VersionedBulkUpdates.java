package ru.akvine.zond.rules.support.hibernate;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;

import java.beans.Introspector;
import java.util.Locale;
import java.util.Set;
import ru.akvine.zond.rules.support.EntityMapping;
import ru.akvine.zond.rules.support.RepositoryEntities;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.SqlTokens;

/** Массовый UPDATE должен изменить версию, иначе следующая запись устаревшей копии сможет пройти. */
public final class VersionedBulkUpdates {
    private static final Set<String> END_SET = Set.of("where", "returning", "from", "order", "limit", ";");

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

    private static void inspect(Review scan, HibernateMappings mappings, SqlSources.Query query) {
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
        if (!text.stripLeading().regionMatches(true, 0, "update", 0, 6)
                && !text.stripLeading().startsWith("/*") && !text.stripLeading().startsWith("--")) {
            return;
        }
        SqlTokens tokens = SqlTokens.parse(text);
        if (!tokens.singleStatement() || !tokens.is(0, "update") || !tokens.identifier(1)
                || !query.nativeSql() && tokens.is(1, "versioned")) {
            return;
        }
        int set = tokens.find(2, 0, "set");
        if (set < 2 || set > tokens.qualifiedNameEnd(1) + 3) {
            return;
        }
        ClassOrInterfaceDeclaration target = query.nativeSql()
                ? tokens.is(2, ".") ? null : mappings.byTable(tokens.name(1)).orElse(null)
                : OrmCalls.root(text, mappings, false).orElse(null);
        if (target == null) {
            return;
        }
        Version version = findVersion(target, mappings);
        if (version == null) {
            return;
        }
        String key = query.nativeSql() ? version.column() : version.property();
        if (key.isEmpty() || changesVersion(tokens, set + 1, key.toLowerCase(Locale.ROOT))) {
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

    private static Version findVersion(ClassOrInterfaceDeclaration owner, HibernateMappings mappings) {
        for (int i = 0; i < 16 && owner != null; i++) {
            for (FieldDeclaration field : owner.getFields()) {
                if (!field.isStatic() && !field.isTransient() && HibernateMappings.jpa(field, "Version").isPresent()) {
                    return version(field, field.getVariable(0).getNameAsString(), mappings);
                }
            }
            for (MethodDeclaration method : owner.getMethods()) {
                String name = method.getNameAsString();
                if (method.getParameters().isEmpty() && name.startsWith("get") && name.length() > 3
                        && HibernateMappings.jpa(method, "Version").isPresent()) {
                    return version(method, Introspector.decapitalize(name.substring(3)), mappings);
                }
            }
            owner = mappings.classes().parent(owner).filter(type -> HibernateMappings.jpa(type, "MappedSuperclass").isPresent()
                    || HibernateMappings.jpa(type, "Entity").isPresent()).orElse(null);
        }
        return null;
    }

    private static Version version(NodeWithAnnotations<?> member, String property, HibernateMappings mappings) {
        String inferred = EntityMapping.snakeCase(property);
        String column = HibernateMappings.jpa(member, "Column")
                .map(mapping -> mappings.stringOr(mapping, "name", inferred)).orElse(inferred);
        return new Version(property, HibernateMappings.normalize(column));
    }

    private static boolean changesVersion(SqlTokens sql, int first, String version) {
        int start = first;
        for (int i = first; i <= sql.size(); i++) {
            boolean end = !sql.has(i) || sql.depth(i) == 0 && END_SET.contains(sql.symbol(i));
            if (!end && !(sql.depth(i) == 0 && sql.is(i, ","))) {
                continue;
            }
            int target = sql.qualifiedNameEnd(start);
            if (!sql.identifier(start) || !sql.is(target + 1, "=") || i <= target + 2) {
                return true; // Форма присваивания неизвестна, в том числе кортеж или неполный SQL.
            }
            if (sql.name(target).equals(version) && !unchanged(sql, target + 2, i, version)) {
                return true;
            }
            if (end) {
                break;
            }
            start = i + 1;
        }
        return false;
    }

    private static boolean unchanged(SqlTokens sql, int start, int end, String version) {
        while (sql.is(start, "(") && sql.close(start) == end - 1) {
            start++;
            end--;
        }
        int name = sql.qualifiedNameEnd(start);
        if (!sql.name(name).equals(version)) {
            return false;
        }
        return name + 1 == end || name + 3 == end && (sql.is(name + 1, "+") || sql.is(name + 1, "-"))
                && sql.is(name + 2, "0");
    }
}
