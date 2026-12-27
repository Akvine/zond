package ru.akvine.zond.rules.support.cache;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.CacheAnnotations;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringConditions;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Единая модель декларативных операций кеша на модуль, включая значения @CacheConfig и @Caching. */
public final class CacheOperations {
    public static final String READ = "Cacheable";
    public static final String PUT = "CachePut";
    public static final String EVICT = "CacheEvict";
    private static final Set<String> KINDS = Set.of(READ, PUT, EVICT);
    private static final Set<String> CONFIG = Set.of("CacheConfig");
    private static final Set<String> NAMES = Set.of("value", "cacheNames");
    private final CacheManagers managers;
    private final List<Operation> operations;
    private final Map<MethodDeclaration, List<Operation>> methods = new IdentityHashMap<>();

    public record Region(String manager, String name) {
    }

    public record Operation(MethodDeclaration method, AnnotationExpr annotation, String kind, List<String> names,
            CacheManagers.Policy manager, boolean customResolver, boolean customKey, String key, String condition,
            String unless, boolean sync, boolean early, boolean allEntries) {
        public boolean active() {
            return manager.enabled() && !condition.equalsIgnoreCase("false")
                    && !unless.equalsIgnoreCase("true");
        }

        public boolean conditional() {
            return !condition.isEmpty() && !condition.equalsIgnoreCase("true");
        }

        public boolean resolved() {
            return !customResolver && !names.isEmpty();
        }

        public List<Region> regions() {
            if (!resolved()) {
                return List.of();
            }
            return names.stream().map(name -> new Region(manager.id(), name)).toList();
        }
    }

    public static CacheOperations of(Review scan) {
        return scan.context().indexes().module(CacheOperations.class, () -> new CacheOperations(scan));
    }

    private CacheOperations(Review scan) {
        managers = new CacheManagers(scan);
        SpringConditions conditions = SpringConditions.of(scan.context());
        ProjectClasses classes = scan.classes();
        List<Operation> all = new ArrayList<>();
        for (ClassOrInterfaceDeclaration type : classes.all()) {
            List<AnnotationExpr> onType = CacheAnnotations.find(type, KINDS);
            Optional<AnnotationExpr> config = CacheAnnotations.find(type, CONFIG).stream().findFirst();
            for (MethodDeclaration method : type.getMethods()) {
                if (method.isPrivate() || method.isStatic() || method.getAnnotations().isEmpty() && onType.isEmpty()) {
                    continue;
                }
                List<AnnotationExpr> own = CacheAnnotations.find(method, KINDS);
                if (own.isEmpty() && (!method.isPublic() || onType.isEmpty())) {
                    continue;
                }
                if (TestClasses.isInside(method) || conditions.match(type) == SpringConditions.Match.NO
                        || conditions.match(method) == SpringConditions.Match.NO) {
                    continue;
                }
                List<Operation> declared = new ArrayList<>();
                for (AnnotationExpr annotation : own.isEmpty() ? onType : own) {
                    Operation operation = operation(method, annotation, config, classes);
                    declared.add(operation);
                    all.add(operation);
                }
                methods.put(method, List.copyOf(declared));
            }
        }
        operations = List.copyOf(all);
    }

    public List<Operation> all() {
        return operations;
    }

    public List<Operation> of(MethodDeclaration method) {
        return methods.getOrDefault(method, List.of());
    }

    public CacheManagers.Policy injection(String name) {
        return managers.injection(name);
    }

    private Operation operation(MethodDeclaration method, AnnotationExpr annotation,
            Optional<AnnotationExpr> config, ProjectClasses classes) {
        List<Expression> names = AnnotationValues.expressions(annotation, NAMES);
        if (names.isEmpty() && config.isPresent()) {
            names = AnnotationValues.expressions(config.get(), NAMES);
        }
        Set<String> regions = new LinkedHashSet<>();
        for (Expression expression : names) {
            AnnotationValues.text(expression, classes).filter(name -> !name.isBlank() && !name.contains("${"))
                    .ifPresent(regions::add);
        }
        String manager = option(annotation, config, "cacheManager", classes);
        String resolver = option(annotation, config, "cacheResolver", classes);
        String generator = option(annotation, config, "keyGenerator", classes);
        String key = option(annotation, Optional.empty(), "key", classes);
        boolean customKey = key.isEmpty() && (!generator.isEmpty() || managers.customGenerator());
        return new Operation(method, annotation, annotation.getName().getIdentifier(), List.copyOf(regions),
                managers.resolve(manager), !resolver.isEmpty() || manager.equals("?"), customKey, key,
                option(annotation, Optional.empty(), "condition", classes),
                option(annotation, Optional.empty(), "unless", classes),
                CacheAnnotations.flag(annotation, "sync"), CacheAnnotations.flag(annotation, "beforeInvocation"),
                CacheAnnotations.flag(annotation, "allEntries"));
    }

    private String option(AnnotationExpr source, Optional<AnnotationExpr> config, String key, ProjectClasses classes) {
        Optional<Expression> explicit = Queries.member(source, key);
        if (explicit.isPresent()) {
            String result = AnnotationValues.text(explicit.get(), classes).orElse("?").trim();
            if (!result.isBlank()) {
                return result;
            }
        }
        return config.flatMap(annotation -> CacheAnnotations.option(annotation, key, classes)).orElse("");
    }
}
