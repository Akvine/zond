package ru.akvine.zond.rules.support;

import static ru.akvine.zond.rules.support.Evidence.*;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import java.util.regex.*;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.rules.files.DbSchema;

@UtilityClass
public class PersistenceFacts {
    private static final Pattern SETTER = Pattern.compile("set[A-Z].*");
    private static final Pattern FIELD = Pattern.compile("\\w+");

    public boolean setter(MethodCallExpr c) {
        return c.getArguments().size() == 1
                && SETTER.matcher(c.getNameAsString()).matches();
    }

    public Optional<DbSchema.Table> table(Review scan, ClassOrInterfaceDeclaration entity) {
        return EntityMapping.tableName(entity, scan.classes())
                .flatMap(name -> DbSchema.of(scan.context()).visibleFrom(entity).find(name))
                .filter(t -> !t.isOpaque() && !t.isAmbiguous());
    }

    public Optional<ClassOrInterfaceDeclaration> entity(Review scan, MethodDeclaration m) {
        return m.findAncestor(ClassOrInterfaceDeclaration.class)
                .flatMap(repo -> RepositoryEntities.entityOf(repo, scan.classes()));
    }

    private static final Pattern JOIN = Pattern.compile("(?i)\\bjoin\\s+fetch\\s+\\w+\\.(\\w+)\\b");
    private static final Pattern PATH = Pattern.compile("\"(\\w+)\"");

    // Только параллельные коллекции корневой сущности. Одиночные ссылки не перемножают строки.
    public Set<String> fetched(Review scan, MethodDeclaration m, boolean bags) {
        Set<String> fields = new LinkedHashSet<>();
        if (bags) {
            Matcher joins = JOIN.matcher(Queries.find(m).flatMap(Queries::text).orElse(""));
            while (joins.find()) {
                fields.add(joins.group(1));
            }
        } else {
            Matcher paths = PATH.matcher(annotation(m, "EntityGraph", "attributePaths"));
            while (paths.find()) {
                fields.add(paths.group(1));
            }
            String path = annotation(m, "EntityGraph", "attributePaths");
            if (FIELD.matcher(path).matches()) {
                fields.add(path);
            }
        }
        if (fields.size() < 2) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        entity(scan, m).ifPresent(e -> {
            for (FieldDeclaration f : e.getFields()) {
                if (!Annotations.hasAny(f, Set.of("OneToMany", "ManyToMany", "ElementCollection"))) {
                    continue;
                }
                if (bags && Annotations.hasAny(f, Set.of("OrderColumn", "ListIndexBase"))) {
                    continue;
                }
                for (VariableDeclarator v : f.getVariables()) {
                    String type = LocalTypes.typeName(v.getType());
                    if (fields.contains(v.getNameAsString())
                            && (!bags || type.equals("List") || type.equals("Collection"))) {
                        result.add(v.getNameAsString());
                    }
                }
            }
        });
        return result;
    }

    public boolean unflushed(MethodCallExpr end, MethodDeclaration m) {
        for (MethodCallExpr start : inside(m)
                .filter(c -> entityManager(c)
                        && before(c, end)
                        && sameReceiver(end, c)
                        && named(c, "find", "getReference", "persist", "merge", "remove"))
                .toList()) {
            if (inside(m).anyMatch(c -> named(c, "flush", "clear") && sameReceiver(c, end) && between(start, c, end))) {
                continue;
            }
            boolean clearing = named(end, "clear");
            if (clearing && named(start, "persist", "merge", "remove")) {
                return true;
            }
            if (!clearing && end.getArguments().isEmpty()) {
                continue;
            }
            Optional<VariableDeclarator> obj = assigned(start);
            if (obj.isEmpty()
                    || !clearing
                            && LocalTypes.findDeclaration(end.getArgument(0)).orElse(null) != obj.get()) {
                continue;
            }
            if (inside(m)
                    .anyMatch(c -> setter(c)
                            && between(start, c, end)
                            && c.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == obj.get())) {
                return true;
            }
        }
        return false;
    }
}
