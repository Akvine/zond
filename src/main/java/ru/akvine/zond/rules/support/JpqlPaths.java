package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Имена сущностей и пути JPQL. У каждого подзапроса своя таблица псевдонимов. */
public final class JpqlPaths {
    private static final String IDENTIFIER = "[\\p{L}_$][\\p{L}\\d_$]*";
    private static final String QUALIFIED = IDENTIFIER + "(?:\\s*\\.\\s*" + IDENTIFIER + ")*+";
    private static final String DOMAIN_ENTITY = "#{#entityName}";
    private static final Pattern REPOSITORY_ENTITY = Pattern.compile("#\\{\\s*#entityName\\s*}");
    private static final Pattern SPEL = Pattern.compile("[:?][#$]\\{");
    private static final Pattern WORDS = Pattern.compile("[:#]?" + QUALIFIED + "|[(),=]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern PATH = Pattern.compile("\\.");
    private static final Set<String> RESERVED = Set.of(
            "where", "join", "left", "right", "inner", "outer", "cross", "full", "on", "set", "order", "group",
            "having", "fetch", "union", "limit", "with", "as", "and", "or", "select", "from", "using", "offset",
            "except", "intersect", "returning", ")", "(", ",");
    private static final Set<String> SET_OPERATIONS = Set.of("union", "except", "intersect");

    private final ProjectClasses classes;
    private final Map<String, Optional<ClassOrInterfaceDeclaration>> entities = new HashMap<>();

    public JpqlPaths(ProjectClasses classes) {
        this.classes = classes;
        for (ClassOrInterfaceDeclaration type : classes.all()) {
            Optional<AnnotationExpr> entity = Annotations.find(type, "Entity");
            if (entity.isEmpty() || type.isInterface()) {
                continue;
            }
            String name = Queries.member(entity.get(), "name").flatMap(QueryTexts::constant)
                    .filter(value -> !value.isBlank()).orElse(type.getNameAsString());
            register(name, type);
            type.getFullyQualifiedName().ifPresent(qualified -> register(qualified, type));
        }
    }

    public void register(String name, ClassOrInterfaceDeclaration type) {
        // У двух модулей в одном исходном дереве могут быть разные классы с тем же именем сущности.
        entities.merge(name, Optional.of(type), (first, second) ->
                first.orElse(null) == type ? first : Optional.empty());
    }

    public Optional<ClassOrInterfaceDeclaration> entity(String name) {
        return entities.getOrDefault(name, Optional.empty());
    }

    public Set<String> missing(String query, Optional<MethodDeclaration> repositoryMethod) {
        String text = SqlLexer.mask(query);
        if (text.indexOf('#') >= 0 || text.contains("${")) {
            text = expandExpressions(text, repositoryMethod);
        }
        Set<String> missing = new LinkedHashSet<>();
        for (Scope scope : Scope.split(text)) {
            scope.resolve(this, missing);
        }
        return missing;
    }

    public String expandExpressions(String text, Optional<MethodDeclaration> repositoryMethod) {
        Matcher domain = REPOSITORY_ENTITY.matcher(text);
        if (domain.find()) {
            Optional<ClassOrInterfaceDeclaration> owner = repositoryMethod
                    .flatMap(method -> method.findAncestor(ClassOrInterfaceDeclaration.class))
                    .flatMap(repository -> RepositoryEntities.entityOf(repository, classes));
            String entityName = owner.flatMap(ClassOrInterfaceDeclaration::getFullyQualifiedName)
                    .orElseGet(() -> owner.map(ClassOrInterfaceDeclaration::getNameAsString).orElse(DOMAIN_ENTITY));
            text = domain.replaceAll(Matcher.quoteReplacement(entityName));
        }
        Matcher expression = SPEL.matcher(text);
        StringBuilder plain = new StringBuilder();
        int start = 0;
        while (expression.find(start)) {
            plain.append(text, start, expression.start()).append(' ');
            start = RepositoryBindings.expressionEnd(text, expression.end());
        }
        return plain.append(text, start, text.length()).toString();
    }

    public Optional<ClassOrInterfaceDeclaration> resolve(String target, Scope scope) {
        int dot = target.indexOf('.');
        if (dot >= 0) {
            String alias = target.substring(0, dot).toLowerCase(Locale.ROOT);
            if (scope.aliases.containsKey(alias)) {
                return scope.aliases.get(alias).flatMap(type ->
                        JpaProperties.typeOf(type, Arrays.asList(PATH.split(target.substring(dot + 1))), classes));
            }
        }
        return entity(target);
    }

    public static final class Scope {
        private final Scope outer;
        private final List<String> words = new ArrayList<>();
        private final Map<String, Optional<ClassOrInterfaceDeclaration>> aliases = new HashMap<>();

        public Scope(Scope outer) {
            this.outer = outer;
        }

        // Разбор без рекурсии. Внутренний SELECT наследует внешние имена и может их затенять.
        public static List<Scope> split(String text) {
            List<Scope> scopes = new ArrayList<>();
            Scope scope = new Scope(null);
            scopes.add(scope);
            int depth = 0;
            Deque<Integer> subqueries = new ArrayDeque<>();
            Matcher matcher = WORDS.matcher(text);
            String previous = "";
            while (matcher.find()) {
                String token = matcher.group();
                if (token.indexOf('.') >= 0) {
                    token = WHITESPACE.matcher(token).replaceAll("");
                }
                if (previous.equals("(") && (token.equalsIgnoreCase("select") || token.equalsIgnoreCase("from"))) {
                    if (subqueries.size() >= 64) {
                        return List.of();
                    }
                    subqueries.push(depth);
                    scope = new Scope(scope);
                    scopes.add(scope);
                }
                if (token.equals("(")) {
                    depth++;
                } else if (token.equals(")")) {
                    if (!subqueries.isEmpty() && subqueries.peek() == depth) {
                        scope = scope.outer;
                        subqueries.pop();
                    }
                    depth--;
                } else if (SET_OPERATIONS.contains(token.toLowerCase(Locale.ROOT))) {
                    scope = new Scope(scope.outer);
                    scopes.add(scope);
                }
                scope.words.add(token);
                previous = token;
            }
            return scopes;
        }

        public void resolve(JpqlPaths paths, Set<String> missing) {
            if (outer != null) {
                aliases.putAll(outer.aliases);
            }
            // Сначала FROM / JOIN. SELECT со ссылками на эти имена стоит раньше их объявления.
            bindAliases(paths);
            checkAssignments(paths, missing);
            for (String token : words) {
                int dot = token.indexOf('.');
                if (dot > 0) {
                    String alias = token.substring(0, dot).toLowerCase(Locale.ROOT);
                    aliases.getOrDefault(alias, Optional.empty())
                            .flatMap(owner -> JpaProperties.findMissing(owner,
                                    Arrays.asList(PATH.split(token.substring(dot + 1))), paths.classes))
                            .ifPresent(missing::add);
                }
            }
        }

        // UPDATE Buyer SET name = ..., address.city = ... не требует псевдонима.
        // Просматриваем только левые части присваиваний, пропускаем аргументы функций и WHERE.
        public void checkAssignments(JpqlPaths paths, Set<String> missing) {
            if (!word(0).equalsIgnoreCase("update")) {
                return;
            }
            int entity = word(1).equalsIgnoreCase("versioned") ? 2 : 1;
            Optional<ClassOrInterfaceDeclaration> owner = paths.entities.getOrDefault(word(entity), Optional.empty());
            if (owner.isEmpty()) {
                return;
            }
            int depth = 0;
            for (int i = entity + 1; i < words.size(); i++) {
                String token = word(i).toLowerCase(Locale.ROOT);
                if (token.equals("(")) {
                    depth++;
                } else if (token.equals(")")) {
                    depth--;
                }
                if (depth != 0) {
                    continue;
                }
                if (token.equals("where")) {
                    return;
                }
                if ((token.equals("set") || token.equals(",")) && word(i + 2).equals("=")) {
                    String[] path = PATH.split(word(i + 1));
                    if (path.length == 1 || !aliases.containsKey(path[0].toLowerCase(Locale.ROOT))) {
                        JpaProperties.findMissing(owner.get(), Arrays.asList(path), paths.classes).ifPresent(missing::add);
                    }
                }
            }
        }

        public Optional<ClassOrInterfaceDeclaration> alias(String name) {
            return aliases.getOrDefault(name.toLowerCase(Locale.ROOT), Optional.empty());
        }

        public void bindAliases(JpqlPaths paths) {
            int depth = 0;
            boolean from = false;
            for (int i = 0; i < words.size(); i++) {
                String keyword = word(i).toLowerCase(Locale.ROOT);
                if (keyword.equals("(")) {
                    depth++;
                } else if (keyword.equals(")")) {
                    depth--;
                }
                if (depth != 0) {
                    continue;
                }
                if (keyword.equals("from")) {
                    from = true;
                } else if (keyword.equals("where") || keyword.equals("order") || keyword.equals("group")) {
                    from = false;
                }
                boolean join = keyword.equals("join");
                if (!(keyword.equals("from") || keyword.equals("update") || join || from && keyword.equals(","))) {
                    continue;
                }
                int target = i + 1;
                if (join && word(target).equalsIgnoreCase("fetch")) {
                    target++;
                }
                int aliasIndex = word(target + 1).equalsIgnoreCase("as") ? target + 2 : target + 1;
                String alias = word(aliasIndex).toLowerCase(Locale.ROOT);
                if (!alias.isEmpty() && !RESERVED.contains(alias)) {
                    aliases.put(alias, paths.resolve(word(target), this));
                    i = aliasIndex;
                } else if (!word(target).equals("(")) {
                    i = target;
                }
            }
        }

        public String word(int index) {
            return index < words.size() ? words.get(index) : "";
        }
    }
}
