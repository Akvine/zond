package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Корневые атрибуты, включённые в запрос. Пустой Optional означает неопределённый план. */
public final class RepositoryFetch {
    private static final Pattern JOIN = Pattern.compile("(?i)\\bjoin\\s+fetch\\s+\\w+\\.(\\w+)");

    private RepositoryFetch() {}

    public static Optional<Set<String>> paths(MethodCallExpr load, ProjectClasses classes) {
        Optional<ClassOrInterfaceDeclaration> repo =
                load.getScope().flatMap(s -> RepositoryEntities.repositoryOf(s, classes));
        if (repo.isEmpty()) {
            return Optional.of(Set.of());
        }
        List<MethodDeclaration> queries = repo.get().getMethodsByName(load.getNameAsString()).stream()
                .filter(m -> m.getParameters().size() == load.getArguments().size())
                .toList();
        if (queries.size() > 1) {
            MethodDeclaration target = Types.declaration(load).orElse(null);
            if (target != null && queries.stream().anyMatch(q -> q == target)) {
                queries = List.of(target);
            } else {
                queries = queries.stream()
                        .filter(q -> {
                            for (int i = 0; i < q.getParameters().size(); i++) {
                                Expression value = load.getArgument(i);
                                String type = value.isStringLiteralExpr()
                                        ? "String"
                                        : value.isIntegerLiteralExpr()
                                                ? "int"
                                                : value.isLongLiteralExpr()
                                                        ? "long"
                                                        : LocalTypes.typeOf(value)
                                                                .orElse("");
                                if (!q.getParameter(i).getTypeAsString().equals(type)) {
                                    return false;
                                }
                            }
                            return true;
                        })
                        .toList();
            }
            if (queries.size() != 1) {
                return Optional.empty();
            }
        }
        Set<String> loaded = new HashSet<>();
        for (MethodDeclaration query : queries) {
            Optional<AnnotationExpr> graph = Annotations.find(query, "EntityGraph");
            if (graph.isPresent()) {
                List<Expression> paths = AnnotationValues.expressions(graph.get(), Set.of("attributePaths"));
                if (paths.isEmpty()) {
                    String name = Evidence.member(graph.get(), "value");
                    if (name.isBlank()
                            || RepositoryEntities.entityOf(repo.get(), classes)
                                    .filter(type -> named(type, name, classes, loaded))
                                    .isEmpty()) {
                        return Optional.empty();
                    }
                }
                for (Expression path : paths) {
                    Optional<String> value = AnnotationValues.text(path, classes);
                    if (value.isEmpty()) {
                        return Optional.empty();
                    }
                    loaded.add(value.get().split("\\.", 2)[0]);
                }
            }
            Optional<AnnotationExpr> annotation = Annotations.find(query, "Query");
            if (annotation.isPresent()) {
                for (Expression e : AnnotationValues.expressions(annotation.get(), Set.of("value"))) {
                    Optional<String> text = AnnotationValues.text(e, classes);
                    if (text.isEmpty()) {
                        return Optional.empty();
                    }
                    Matcher match = JOIN.matcher(text.get());
                    while (match.find()) {
                        loaded.add(match.group(1));
                    }
                }
            }
        }
        return Optional.of(Set.copyOf(loaded));
    }

    private static boolean named(
            ClassOrInterfaceDeclaration type, String name, ProjectClasses classes, Set<String> loaded) {
        for (AnnotationExpr annotation : type.getAnnotations()) {
            for (AnnotationExpr graph : annotation.findAll(AnnotationExpr.class)) {
                if (!graph.getName().getIdentifier().equals("NamedEntityGraph")
                        || !name.equals(Evidence.member(graph, "name"))) {
                    continue;
                }
                if ("true".equals(Evidence.member(graph, "includeAllAttributes"))) {
                    type.getFields().forEach(f -> f.getVariables().forEach(v -> loaded.add(v.getNameAsString())));
                }
                for (Expression item : AnnotationValues.expressions(graph, Set.of("attributeNodes"))) {
                    if (!(item instanceof AnnotationExpr node)) {
                        return false;
                    }
                    for (Expression e : AnnotationValues.expressions(node, Set.of("value"))) {
                        Optional<String> field = AnnotationValues.text(e, classes);
                        if (field.isEmpty()) {
                            return false;
                        }
                        loaded.add(field.get());
                    }
                }
                return true;
            }
        }
        return false;
    }
}
