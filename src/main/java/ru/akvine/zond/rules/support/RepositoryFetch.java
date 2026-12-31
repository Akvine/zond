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
    private static final Pattern JOIN = Pattern.compile(
            "(?i)\\bjoin\\s+fetch\\s+([\\w$]+)\\s*\\.\\s*([\\w$]+(?:\\s*\\.\\s*[\\w$]+)*+)");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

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
            String path = prefix + WHITESPACE.matcher(join.group(2)).replaceAll("");
            loaded.add(path);
            for (int dot = path.indexOf('.'); dot > 0 && dot < 512; dot = path.indexOf('.', dot + 1)) {
                loaded.add(path.substring(0, dot));
            }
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
            return AnnotationValues.text(LocalTypes.initialExpression(load.getArgument(0)), classes)
                    .flatMap(RepositoryFetch::plan).map(Plan::loaded);
        }
        Optional<ClassOrInterfaceDeclaration> repo =
                load.getScope().flatMap(s -> RepositoryEntities.repositoryOf(s, classes));
        if (repo.isEmpty()) {
            return Optional.of(Set.of());
        }
        Set<String> common = null;
        for (MethodDeclaration query : selected(load, repo.get())) {
            Optional<Set<String>> paths = paths(query, repo.get(), classes);
            if (paths.isEmpty() || common != null && !common.equals(paths.get())) {
                return Optional.empty();
            }
            common = paths.get();
        }
        return Optional.of(common == null ? Set.of() : common);
    }

    public static Optional<Set<String>> paths(MethodDeclaration query, ClassOrInterfaceDeclaration repo,
                                              ProjectClasses classes) {
        Set<String> loaded = new HashSet<>();
        Optional<AnnotationExpr> graph = Annotations.findEffective(query, Set.of("EntityGraph"))
                .filter(a -> AnnotationOrigin.matches(a, "org.springframework.data.jpa.repository"));
        if (graph.isPresent()) {
            List<Expression> paths = AnnotationValues.expressions(graph.get(), Set.of("attributePaths"));
            if (paths.isEmpty()) {
                String name = Evidence.member(graph.get(), "value");
                if (name.isBlank()
                        || RepositoryEntities.entityOf(repo, classes)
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
        return Optional.of(Set.copyOf(loaded));
    }

    /** Если сигнатура неоднозначна, можно опираться только на одинаковые планы всех перегрузок. */
    public static List<MethodDeclaration> selected(MethodCallExpr load, ClassOrInterfaceDeclaration repo) {
        List<MethodDeclaration> queries = repo.getMethodsByName(load.getNameAsString()).stream()
                .filter(method -> method.getParameters().size() == load.getArguments().size()).toList();
        if (queries.size() <= 1) {
            return queries;
        }
        MethodDeclaration target = Types.declaration(load)
                .filter(resolved -> queries.stream().anyMatch(query -> query == resolved))
                .or(() -> InvocationOverloads.select(load, repo, queries)).orElse(null);
        if (target != null) {
            return List.of(target);
        }
        List<MethodDeclaration> matching = queries.stream().filter(method -> matches(load, method)).toList();
        return matching.size() == 1 ? matching : queries;
    }

    public static boolean matches(MethodCallExpr load, MethodDeclaration method) {
        for (int i = 0; i < method.getParameters().size(); i++) {
            Expression value = load.getArgument(i);
            String actual = LocalTypes.typeOf(value).orElse("");
            if (actual.isEmpty() || !LocalTypes.typeName(method.getParameter(i).getType()).equals(actual)) {
                return false;
            }
        }
        return true;
    }

    public static Optional<String> jpql(MethodCallExpr load, ProjectClasses classes) {
        if (load.getNameAsString().equals("createQuery") && !load.getArguments().isEmpty()
                && load.getScope().flatMap(LocalTypes::typeOf).filter(Set.of("EntityManager", "Session")::contains)
                .isPresent()) {
            return AnnotationValues.text(LocalTypes.initialExpression(load.getArgument(0)), classes);
        }
        return load.getScope().flatMap(scope -> RepositoryEntities.repositoryOf(scope, classes))
                .map(repo -> selected(load, repo))
                .filter(methods -> methods.size() == 1)
                .flatMap(methods -> Annotations.findEffective(methods.getFirst(), Set.of("Query")))
                .filter(annotation -> !Queries.isNative(annotation))
                .flatMap(annotation -> AnnotationValues.expressions(annotation, Set.of("value")).stream().findFirst())
                .flatMap(value -> AnnotationValues.text(value, classes));
    }

    public static Optional<String> rootAlias(String jpql) {
        Matcher root = ROOT.matcher(outerQuery(jpql));
        return root.find() && (root.group(1) == null || root.group(1).equalsIgnoreCase(root.group(3)))
                ? Optional.of(root.group(3).toLowerCase(Locale.ROOT)) : Optional.empty();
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
                Map<String, AnnotationExpr> subgraphs = new HashMap<>();
                for (Expression item : AnnotationValues.expressions(graph, Set.of("subgraphs"))) {
                    if (item instanceof AnnotationExpr subgraph) {
                        subgraphs.put(Evidence.member(subgraph, "name"), subgraph);
                    }
                }
                return attributes(graph, "", subgraphs, classes, loaded, 8);
            }
        }
        return false;
    }

    public static boolean attributes(AnnotationExpr graph, String prefix, Map<String, AnnotationExpr> subgraphs,
                                     ProjectClasses classes, Set<String> loaded, int remaining) {
        if (remaining <= 0 || prefix.length() > 512 || loaded.size() > 256) {
            return false;
        }
        for (Expression item : AnnotationValues.expressions(graph, Set.of("attributeNodes"))) {
            if (!(item instanceof AnnotationExpr node)) {
                return false;
            }
            for (Expression e : AnnotationValues.expressions(node, Set.of("value"))) {
                Optional<String> value = AnnotationValues.text(e, classes);
                if (value.isEmpty()) {
                    return false;
                }
                String path = prefix + value.get();
                String key = Evidence.member(node, "subgraph");
                if (loaded.add(path) && !key.isBlank() && (!subgraphs.containsKey(key)
                        || !attributes(subgraphs.get(key), path + ".", subgraphs, classes, loaded, remaining - 1))) {
                    return false;
                }
            }
        }
        return true;
    }
}
