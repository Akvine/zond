package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Корневые атрибуты, включённые в запрос. Пустой Optional означает неопределённый план. */
public final class RepositoryFetch {
    private static final Pattern ROOT = Pattern.compile("(?i)^\\s*(?:select\\s+(?:distinct\\s+)?([\\w$]+)\\s+)?"
            + "from\\s+([\\w.$]+)\\s+(?:as\\s+)?([\\w$]+)\\b");
    private static final Pattern JOIN = Pattern.compile("(?i)\\bjoin\\s+fetch\\s+([\\w$]+)\\s*\\.\\s*([\\w$]+)");

    private static final Pattern ALIAS = Pattern.compile("(?i)\\s+(?:as\\s+)?([\\w$]+)\\b");
    private static final Set<String> KEYWORDS = Set.of("left", "right", "inner", "outer", "full", "join",
            "where", "order", "group", "on", "with", "having", "fetch", "limit", "offset", "union", "cross");

    private RepositoryFetch() {}

    public record Plan(String entity, Set<String> loaded) {
    }

    /** JOIN FETCH родителя не инициализирует одноимённый атрибут корневой сущности. */
    public static Optional<Plan> plan(String jpql) {
        String query = outerQuery(jpql);
        Matcher root = ROOT.matcher(query);
        if (!root.find() || root.group(1) != null && !root.group(1).equalsIgnoreCase(root.group(3))) {
            return Optional.empty();
        }
        String name = root.group(2);
        Set<String> loaded = new HashSet<>();
        Map<String, String> aliases = new HashMap<>();
        aliases.put(root.group(3).toLowerCase(Locale.ROOT), "");
        Matcher join = JOIN.matcher(query);
        Matcher alias = ALIAS.matcher(query);
        while (join.find()) {
            String prefix = aliases.get(join.group(1).toLowerCase(Locale.ROOT));
            if (prefix == null || prefix.length() > 512) {
                continue;
            }
            String path = prefix + join.group(2);
            loaded.add(path);
            if (alias.region(join.end(), query.length()).lookingAt()) {
                String symbol = alias.group(1).toLowerCase(Locale.ROOT);
                if (!KEYWORDS.contains(symbol)) {
                    aliases.putIfAbsent(symbol, path + ".");
                }
            }
        }
        return Optional.of(new Plan(name.substring(name.lastIndexOf('.') + 1), Set.copyOf(loaded)));
    }

    /** Исключаем строковые литералы, комментарии и подзапросы с собственными псевдонимами. */
    public static String outerQuery(String jpql) {
        StringBuilder text = new StringBuilder(jpql.length());
        int depth = 0;
        int index = 0;
        while (index < jpql.length()) {
            char current = jpql.charAt(index++);
            if (current == '\'' || current == '"') {
                while (index < jpql.length() && jpql.charAt(index++) != current) {
                    // Две соседние кавычки закрывают и сразу открывают исключаемый фрагмент.
                }
                text.append(' ');
            } else if (current == '/' && jpql.startsWith("*", index)) {
                int end = jpql.indexOf("*/", index + 1);
                index = end < 0 ? jpql.length() : end + 2;
                text.append(' ');
            } else if (current == '-' && jpql.startsWith("-", index)) {
                int end = jpql.indexOf('\n', index + 1);
                index = end < 0 ? jpql.length() : end + 1;
                text.append(' ');
            } else if (current == '(') {
                depth++;
                text.append(' ');
            } else if (current == ')') {
                depth = Math.max(0, depth - 1);
            } else if (depth == 0) {
                text.append(current);
            }
        }
        return text.toString();
    }

    public static Optional<Set<String>> paths(MethodCallExpr load, ProjectClasses classes) {
        if (load.getNameAsString().equals("createQuery") && !load.getArguments().isEmpty()
                && load.getScope().flatMap(LocalTypes::typeOf).filter(Set.of("EntityManager", "Session")::contains)
                        .isPresent()) {
            return AnnotationValues.text(load.getArgument(0), classes).flatMap(RepositoryFetch::plan).map(Plan::loaded);
        }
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
            Optional<AnnotationExpr> graph = Annotations.findEffective(query, Set.of("EntityGraph"))
                    .filter(a -> AnnotationOrigin.matches(a, "org.springframework.data.jpa.repository"));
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
                    String field = value.get();
                    loaded.add(field);
                    for (int dot = field.indexOf('.'); dot > 0 && dot < 512; dot = field.indexOf('.', dot + 1)) {
                        loaded.add(field.substring(0, dot));
                    }
                }
            }
            Optional<AnnotationExpr> annotation = Annotations.findEffective(query, Set.of("Query"));
            if (annotation.isPresent()) {
                if (Queries.isNative(annotation.get())) {
                    return Optional.empty();
                }
                for (Expression e : AnnotationValues.expressions(annotation.get(), Set.of("value"))) {
                    Optional<Plan> plan = AnnotationValues.text(e, classes).flatMap(RepositoryFetch::plan);
                    if (plan.isEmpty()) {
                        return Optional.empty();
                    }
                    loaded.addAll(plan.get().loaded());
                }
            }
        }
        return Optional.of(Set.copyOf(loaded));
    }

    public static boolean named(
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
